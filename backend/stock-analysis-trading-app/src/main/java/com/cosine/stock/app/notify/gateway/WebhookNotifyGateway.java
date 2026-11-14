package com.cosine.stock.app.notify.gateway;

import com.cosine.stock.domain.notify.ChannelType;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * webhook 类渠道网关（票17）：飞书/企微/通用 三种 payload 形状（官方文档口径）：
 * <ul>
 *   <li>feishu：{"msg_type":"text","content":{"text":...}}；签名 secret 存在时按官方
 *       算法补 timestamp + sign（HMAC-SHA256(key=timestamp+"\n"+secret, data="") → Base64）；</li>
 *   <li>wecom：{"msgtype":"text","text":{"content":...}}；</li>
 *   <li>generic：原始 JSON body {title, message, event_type, timestamp} +
 *       可配置头（header_name，默认 X-Notify-Token）携带 secret。</li>
 * </ul>
 * secret 只进签名/请求头，绝不入日志与错误消息（票09 口径）。
 */
@Component
public class WebhookNotifyGateway implements NotifyGateway {

    private static final Logger log = LoggerFactory.getLogger(WebhookNotifyGateway.class);
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_SNIPPET = 200;

    private final WebClient webClient;

    public WebhookNotifyGateway() {
        this.webClient = WebClient.builder().build();   // LlmTestExe 同款：自建，不依赖 Builder 装配
    }

    @Override
    public Set<ChannelType> supports() {
        return Set.of(ChannelType.FEISHU_WEBHOOK, ChannelType.WECOM_WEBHOOK, ChannelType.GENERIC_WEBHOOK);
    }

    @Override
    public SendResult send(Delivery delivery) {
        String url = delivery.config().get("url");
        if (url == null || url.isBlank()) {
            return new SendResult(false, "webhook url 缺失", 0);
        }
        Map<String, Object> payload = payloadFor(delivery);
        long start = System.nanoTime();
        Integer status;
        try {
            status = webClient.post()
                    .uri(url)
                    .headers(headers -> applyHeaders(headers, delivery))
                    .header("Content-Type", "application/json")
                    .bodyValue(payload)
                    .exchangeToMono(response -> response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(body -> response.statusCode().value()))
                    .block(CALL_TIMEOUT);
        } catch (Exception e) {
            return new SendResult(false, safeError(e.getMessage()), elapsedMs(start));
        }
        long latencyMs = elapsedMs(start);
        if (status == null || status < 200 || status >= 300) {
            return new SendResult(false, "HTTP " + status, latencyMs);
        }
        log.debug("notify delivered: channel={} type={} status={}", delivery.channelId(),
                delivery.channelType(), status);
        return new SendResult(true, null, latencyMs);
    }

    /** 各渠道 payload 形状（S1 断言依据）。 */
    Map<String, Object> payloadFor(Delivery delivery) {
        String text = delivery.title() + "\n" + delivery.message();
        return switch (delivery.channelType()) {
            case FEISHU_WEBHOOK -> {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("msg_type", "text");
                payload.put("content", Map.of("text", text));
                if (delivery.secret() != null && !delivery.secret().isBlank()) {
                    long epochSeconds = Instant.now().getEpochSecond();
                    payload.put("timestamp", String.valueOf(epochSeconds));
                    payload.put("sign", feishuSign(epochSeconds, delivery.secret()));
                }
                yield payload;
            }
            case WECOM_WEBHOOK -> Map.of("msgtype", "text", "text", Map.of("content", text));
            default -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("title", delivery.title());
                body.put("message", delivery.message());
                body.put("event_type", delivery.eventType().name());
                body.put("timestamp", Instant.now().toEpochMilli());
                yield body;
            }
        };
    }

    private void applyHeaders(HttpHeaders headers, Delivery delivery) {
        if (delivery.channelType() != ChannelType.GENERIC_WEBHOOK) {
            return;
        }
        String headerName = delivery.config().getOrDefault("header_name", ChannelType.DEFAULT_HEADER_NAME);
        if (delivery.secret() != null && !delivery.secret().isBlank()) {
            headers.set(headerName, delivery.secret());
        }
    }

    /** 飞书自定义机器人签名（官方算法：string_to_sign 作 HMAC key，空串作数据）。 */
    static String feishuSign(long epochSeconds, String secret) {
        try {
            String stringToSign = epochSeconds + "\n" + secret;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"));
            byte[] signData = mac.doFinal(new byte[0]);
            return Base64.getEncoder().encodeToString(signData);
        } catch (Exception e) {
            throw new IllegalStateException("feishu sign failed", e);
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /** 错误脱敏：去控制字符 + 截断（不含请求头/密钥）。 */
    private static String safeError(String message) {
        if (message == null) {
            return "调用失败";
        }
        String cleaned = message.replaceAll("\\p{Cntrl}", " ").trim();
        return cleaned.length() <= MAX_SNIPPET ? cleaned : cleaned.substring(0, MAX_SNIPPET);
    }
}
