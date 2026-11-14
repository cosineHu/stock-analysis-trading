package com.cosine.stock.app.notify.gateway;

import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.infrastructure.storage.notify.DeviceTokenEntity;
import com.cosine.stock.infrastructure.storage.notify.DeviceTokenStore;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 极光推送网关（M10b，ANDROID_VENDOR 通道实装）：REST v3/push 直调（无 SDK，
 * 服务端仅 HTTP + Basic auth appkey:master-secret——鉴权面在极光侧，不触本仓
 * 密钥存储）。按渠道归属用户扇出其在 device_tokens 的全部 jpush registration_id
 * （客户端 SDK 上报，票02 注册面）。
 *
 * <p>语义对齐 PushDispatch：未配置（app-key/master-secret 缺一）→ ok=false 静默
 * 跳过；无设备 → ok=false；单设备失败不影响其余；HTTP 200 视为受理（无效
 * registration_id 由极光在 body error.code=1011 表达 → 记 failed 并顺手清理
 * 设备行，由客户端重注册自愈）。密钥/registration_id 不入日志（票09 口径）。
 */
@Component
public class JPushGateway implements NotifyGateway {

    private static final Logger log = LoggerFactory.getLogger(JPushGateway.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    /** 极光错误码：registration_id 无效（客户端 token 过期/卸载重装）。 */
    static final int ERROR_INVALID_REGISTRATION = 1011;

    private final NotificationChannelRepository channelRepository;
    private final DeviceTokenStore deviceTokens;
    private final String baseUrl;
    private final String appKey;
    private final String masterSecret;
    private final HttpClient http;

    @Autowired
    public JPushGateway(NotificationChannelRepository channelRepository,
                        DeviceTokenStore deviceTokens,
                        @Value("${app.notify.jpush.base-url:https://api.jpush.cn}") String baseUrl,
                        @Value("${app.notify.jpush.app-key:}") String appKey,
                        @Value("${app.notify.jpush.master-secret:}") String masterSecret) {
        this(channelRepository, deviceTokens, baseUrl, appKey, masterSecret,
                HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
    }

    JPushGateway(NotificationChannelRepository channelRepository, DeviceTokenStore deviceTokens,
                 String baseUrl, String appKey, String masterSecret, HttpClient http) {
        this.channelRepository = channelRepository;
        this.deviceTokens = deviceTokens;
        this.baseUrl = baseUrl == null ? "" : baseUrl.strip();
        this.appKey = appKey == null ? "" : appKey.strip();
        this.masterSecret = masterSecret == null ? "" : masterSecret.strip();
        this.http = http;
    }

    @Override
    public Set<ChannelType> supports() {
        return Set.of(ChannelType.ANDROID_VENDOR);
    }

    @Override
    public SendResult send(Delivery delivery) {
        if (appKey.isEmpty() || masterSecret.isEmpty()) {
            return new SendResult(false, "极光推送未配置（app.notify.jpush.*）", 0);
        }
        Long userId = channelRepository.findById(delivery.channelId())
                .map(c -> c.getUserId()).orElse(0L);
        if (userId == null || userId <= 0) {
            return new SendResult(false, "渠道不存在", 0);
        }
        List<DeviceTokenEntity> tokens = deviceTokens.findByUserId(userId).stream()
                .filter(t -> "jpush".equals(t.getChannel()))
                .toList();
        if (tokens.isEmpty()) {
            return new SendResult(false, "无已注册设备", 0);
        }
        long start = System.nanoTime();
        int ok = 0;
        int failed = 0;
        String lastError = null;
        for (DeviceTokenEntity token : tokens) {
            Result result = pushOne(token.getToken(), delivery.title(), delivery.message());
            if (result.ok()) {
                ok++;
            } else {
                failed++;
                lastError = result.error();
                if (result.invalidRegistration()) {
                    deviceTokens.delete(token);   // 失效 registration_id 顺手清理
                }
            }
        }
        long latency = (System.nanoTime() - start) / 1_000_000L;
        log.debug("jpush fanout: user={} devices={} ok={} failed={}", userId, tokens.size(), ok, failed);
        return ok > 0
                ? new SendResult(true, null, latency)
                : new SendResult(false, "全部设备投递失败（" + failed + "）"
                        + (lastError == null ? "" : "：" + lastError), latency);
    }

    // ─────────────────────────────────────────────── 单设备投递

    record Result(boolean ok, String error, boolean invalidRegistration) {
    }

    /** v3/push：{platform:["android"],audience:{registration_id:[rid]},notification:{android:{alert,title}}}。 */
    Result pushOne(String registrationId, String title, String message) {
        try {
            Map<String, Object> android = new LinkedHashMap<>();
            android.put("alert", message == null ? "" : message);
            android.put("title", title == null ? "" : title);
            Map<String, Object> notification = new LinkedHashMap<>();
            notification.put("android", android);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("platform", List.of("android"));
            body.put("audience", Map.of("registration_id", List.of(registrationId)));
            body.put("notification", notification);

            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v3/push"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                            (appKey + ":" + masterSecret).getBytes(StandardCharsets.UTF_8)))
                    .timeout(TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return new Result(false, safe("HTTP " + response.statusCode()), false);
            }
            // 200 面解析：{msg_id} 受理；{error:{code,message}} 失败（1011 = rid 无效）
            var node = JSON.readTree(response.body());
            if (node.hasNonNull("msg_id")) {
                return new Result(true, null, false);
            }
            int code = node.path("error").path("code").asInt(-1);
            String errMessage = node.path("error").path("message").asText("推送失败");
            return new Result(false, safe(code + ":" + errMessage),
                    code == ERROR_INVALID_REGISTRATION);
        } catch (Exception e) {
            return new Result(false, safe(e.getMessage()), false);
        }
    }

    private static String safe(String message) {
        String cleaned = message == null ? "推送失败"
                : message.replaceAll("\\p{Cntrl}", " ").strip();
        return cleaned.length() <= 120 ? cleaned : cleaned.substring(0, 120);
    }
}
