package com.cosine.stock.infrastructure.notify.webpush;

import nl.martijndwars.webpush.Encoding;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.PushService;
import nl.martijndwars.webpush.Utils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.security.KeyPair;
import java.security.Security;
import java.time.Duration;

/**
 * Web Push 投递器（票 M9-06，§11.3）：VAPID 密钥装配 + RFC 8291 aes128gcm 加密 +
 * RFC 8030 请求（TTL/Urgency/Authorization 头由 webpush 库按规范组装，见
 * {@link VapidSigner} 类注释的选型结论）。
 *
 * <p><b>配置面</b>：{@code app.notify.webpush.*}（application.yaml 从 .env 注入，
 * §9.7 密钥惯例；公钥经 GET /api/settings/push/vapid-public 下发给前端订阅）。
 * 公私钥为 `npx web-push generate-vapid-keys` 同款 base64url（公钥=65B 未压缩点、
 * 私钥=32B 标量）。<b>无配置 → 渠道静默跳过不抛</b>：{@link #configured()}=false，
 * 投递返回 ok=false 计入渠道结果，分发链不受影响。
 *
 * <p>单设备投递失败（网络/4xx/410 失效订阅）以返回值表达，绝不抛出；404/410 由
 * 调用方清理订阅行。密钥绝不入日志与错误消息（票09 口径）。
 */
@Component
public class WebPushSender {

    private static final Logger log = LoggerFactory.getLogger(WebPushSender.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    static {
        // webpush 库的密钥解析/加密直用 BC provider；addProvider 幂等（已存在返回 -1）
        Security.addProvider(new BouncyCastleProvider());
    }

    /** 单条推送结果：statusCode 缺失 = 未触达（本地异常；error 已脱敏截断）。 */
    public record PushResult(boolean ok, Integer statusCode, String error, long latencyMs) {
    }

    /** 投递函数接缝：生产 = 库加密直投；测试可替换记录/断言（无需真服务）。 */
    interface Sender {
        PushResult send(Notification notification);
    }

    private final String publicKey;
    private final String privateKey;
    private final String subject;
    private final int ttlSeconds;
    private final Sender sender;

    private volatile PushService service;

    @Autowired
    public WebPushSender(@Value("${app.notify.webpush.public-key:}") String publicKey,
                         @Value("${app.notify.webpush.private-key:}") String privateKey,
                         @Value("${app.notify.webpush.subject:mailto:admin@example.com}") String subject,
                         @Value("${app.notify.webpush.ttl-sec:3600}") int ttlSeconds) {
        this(publicKey, privateKey, subject, ttlSeconds, null);
    }

    WebPushSender(String publicKey, String privateKey, String subject, int ttlSeconds,
                  Sender sender) {
        this.publicKey = publicKey == null ? "" : publicKey.trim();
        this.privateKey = privateKey == null ? "" : privateKey.trim();
        this.subject = subject == null ? "" : subject.trim();
        this.ttlSeconds = ttlSeconds;
        this.sender = sender != null ? sender : this::productionDelivery;
    }

    /** VAPID 公私钥是否齐备（不齐 = 渠道静默跳过）。 */
    public boolean configured() {
        return !publicKey.isEmpty() && !privateKey.isEmpty();
    }

    /** 下发面公钥（base64url；未配置返回空串，前端据此隐藏订阅入口）。 */
    public String publicKey() {
        return publicKey;
    }

    /**
     * 推一条到单台设备（payload 为 JSON 字符串，由调用方拼装）；未配置/密钥错误/
     * 网络异常均以 ok=false 表达，绝不抛出。
     */
    public PushResult send(String endpoint, String p256dh, String auth, String payload) {
        if (!configured()) {
            return new PushResult(false, null, "web push 未配置（app.notify.webpush.*）", 0);
        }
        Notification notification;
        long start = System.nanoTime();
        try {
            notification = Notification.builder()
                    .endpoint(endpoint)
                    .userPublicKey(p256dh)
                    .userAuth(auth)
                    .payload(payload)
                    .ttl(ttlSeconds)
                    .urgency(Notification.Urgency.NORMAL)
                    .build();
        } catch (Exception e) {
            return new PushResult(false, null, safeError(e.getMessage()), elapsedMs(start));
        }
        PushResult result;
        try {
            result = sender.send(notification);
        } catch (Exception e) {
            result = new PushResult(false, null, safeError(e.getMessage()), elapsedMs(start));
        }
        if (!result.ok()) {
            log.info("web push deliver failed: endpoint={} status={} error={}",
                    safeError(endpoint), result.statusCode(), result.error());
        }
        return result;
    }

    /** 生产投递：库组装加密请求并直投（aes128gcm 编码；连接级超时防悬挂）。 */
    private PushResult productionDelivery(Notification notification) {
        long start = System.nanoTime();
        try {
            PushService svc = service();
            if (svc == null) {
                return new PushResult(false, null, "web push 密钥不可用", elapsedMs(start));
            }
            int status = svc.send(notification, Encoding.AES_128_GCM).statusCode();
            boolean ok = status >= 200 && status < 300;
            return new PushResult(ok, status, ok ? null : "HTTP " + status, elapsedMs(start));
        } catch (Exception e) {
            return new PushResult(false, null, safeError(e.getMessage()), elapsedMs(start));
        }
    }

    /**
     * 惰性构建推送服务：VAPID 密钥经库的 BC 后端解析（base64url）+ 本仓 VapidSigner +
     * 带连接超时的 JDK HttpClient。密钥格式错误在此显形（返回 null = 静默跳过 + WARN）。
     */
    private PushService service() {
        PushService cached = service;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (service == null) {
                try {
                    KeyPair keyPair = new KeyPair(
                            Utils.loadPublicKey(publicKey), Utils.loadPrivateKey(privateKey));
                    service = (PushService) PushService.builder()
                            .withVapidKeyPair(keyPair)
                            .withVapidSubject(subject)
                            .withJwtFactory(new VapidSigner())
                            .withHttpClient(HttpClient.newBuilder()
                                    .connectTimeout(CONNECT_TIMEOUT).build())
                            .build();
                } catch (Exception e) {
                    log.warn("web push service build failed (渠道静默跳过): {}",
                            safeError(e.getMessage()));
                    return null;
                }
            }
            return service;
        }
    }

    /** 错误脱敏：去控制字符 + 截断（不含密钥/请求头）。 */
    private static String safeError(String message) {
        if (message == null) {
            return "推送失败";
        }
        String cleaned = message.replaceAll("\\p{Cntrl}", " ").trim();
        return cleaned.length() <= 200 ? cleaned : cleaned.substring(0, 200);
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
