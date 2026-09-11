package com.cosine.stock.infrastructure.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/**
 * App 端 access token 签验（M10a 票01，§11.5）：自写 HS256 JWT（约 60 行，
 * {@link com.cosine.stock.infrastructure.notify.webpush.VapidSigner} 自写先例——
 * <b>不引新依赖</b>）。配置 {@code app.token.jwt-secret}（§9.7 密钥面，生产 .env
 * 注入；缺省用固定 dev 派生串 SHA-256 出 32B HMAC 键，仅本地开发）。
 *
 * <p>claims：{@code sub}=user_id（字符串，JWT 规范口径）、{@code did}=device_id、
 * {@code exp}=签发 +30min（{@link #ACCESS_TTL_SECONDS}）。验签恒定时间比对 HMAC
 * （{@link MessageDigest#isEqual}），exp 过期即拒；解析/验签失败一律空 Optional
 * （不抛、不泄露失败原因，未认证面由调用方收口 401）。
 *
 * <p>密钥绝不入日志与错误消息（§9.4）。
 */
@Component
public class AccessTokenCodec {

    /** access 有效期（秒）：30min，端点 expires_in 同值。 */
    public static final int ACCESS_TTL_SECONDS = 1800;

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64URL_DECODE = Base64.getUrlDecoder();
    private static final String HEADER_JSON = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
    private static final String HMAC_ALG = "HmacSHA256";
    /** 缺省 dev 派生串（固定值 → 重启不失效；仅本地开发，生产必须注入真密钥）。 */
    private static final String DEV_SECRET_SEED = "stock-analysis-trading:dev:app-token-jwt-secret:v1";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final byte[] secret;
    private final Clock clock;

    public AccessTokenCodec(@Value("${app.token.jwt-secret:}") String configuredSecret, Clock clock) {
        this.secret = deriveSecret(configuredSecret);
        this.clock = clock;
    }

    /** 签发 access JWT（sub=user_id, did=device_id, exp=+30min）。 */
    public String issue(long userId, String deviceId) {
        long exp = Instant.now(clock).plusSeconds(ACCESS_TTL_SECONDS).getEpochSecond();
        String claims = "{\"sub\":\"" + userId + "\",\"did\":" + quote(deviceId) + ",\"exp\":" + exp + "}";
        String signingInput = B64URL.encodeToString(HEADER_JSON.getBytes(StandardCharsets.UTF_8))
                + "." + B64URL.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + B64URL.encodeToString(hmac(signingInput));
    }

    /** 验签 + 过期核对 + claims 形状解析；任何不合法 → 空 Optional（含过期）。 */
    public Optional<DecodedAccessToken> verify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }
        byte[] expected = hmac(parts[0] + "." + parts[1]);
        byte[] provided;
        try {
            provided = B64URL_DECODE.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(expected, provided)) {
            return Optional.empty();
        }
        JsonNode claims;
        try {
            claims = JSON.readTree(new String(B64URL_DECODE.decode(parts[1]), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return Optional.empty();
        }
        long userId;
        String deviceId;
        long exp;
        try {
            userId = Long.parseLong(claims.path("sub").asText());
            deviceId = claims.path("did").asText();
            exp = claims.path("exp").asLong();
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        if (userId <= 0 || deviceId == null || deviceId.isBlank() || exp <= 0) {
            return Optional.empty();
        }
        if (Instant.now(clock).getEpochSecond() >= exp) {
            return Optional.empty();
        }
        return Optional.of(new DecodedAccessToken(userId, deviceId));
    }

    /** 解码结果（Bearer 过滤器装 SecurityContext 用）。 */
    public record DecodedAccessToken(long userId, String deviceId) {
    }

    /** HMAC-SHA256（失败即配置错误，无降级面）。 */
    private byte[] hmac(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret, HMAC_ALG));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("app token jwt hmac failed: " + e.getMessage(), e);
        }
    }

    /** 配置密钥（UTF-8）SHA-256 → 定长 32B HMAC 键；空配置回退 dev 派生串。 */
    private static byte[] deriveSecret(String configured) {
        String seed = configured == null || configured.isBlank() ? DEV_SECRET_SEED : configured.trim();
        try {
            return MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("app token jwt secret derive failed", e);
        }
    }

    /** claims 值引用（did 为客户端可控串，防 JSON 注入）。 */
    private static String quote(String raw) {
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
