package com.cosine.stock.app.user.executor;

import com.cosine.stock.client.dto.AuthDeviceVO;
import com.cosine.stock.client.dto.TokenPairVO;
import com.cosine.stock.client.exception.AuthTokenErrors;
import com.cosine.stock.infrastructure.security.AccessTokenCodec;
import com.cosine.stock.infrastructure.storage.auth.AuthTokenEntity;
import com.cosine.stock.infrastructure.storage.auth.AuthTokenStore;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * App 端 token 认证执行器（M10a 票01，§11.5-1）：refresh opaque 随机 256bit
 * （库存只存 SHA-256 hex，原文仅 login/refresh 响应出现一次，§9.4 不入日志）+
 * access 走无状态 JWT（{@link AccessTokenCodec}，HS256 30min）。
 *
 * <p><b>轮换语义（与表设计的一致性口径）</b>：auth_tokens UNIQUE(user_id, device_id)
 * ——每台设备恰一行，refresh 轮换为<b>原行覆盖写</b>（换新 hash + 回 ACTIVE）；
 * 旧 refresh 因 hash 被覆盖立即失配 → AUTH-TOKEN-04 401（防重放验收口径）。
 * ROTATED 为状态机保留位（行驻留会撞设备唯一键，正常流转不落）；REVOKED 由
 * revoke 落定，Bearer 过滤器逐请求核对行 ACTIVE，吊销即刻断 access（不等 30min
 * 自然过期）。
 *
 * <p>同设备重登录（login 覆盖）同样作废旧 refresh——换机重装/多入口登录安全面。
 */
@Component
public class AuthTokenExe {

    /** device_id 列宽（VARCHAR(64)），fail-closed 上限。 */
    static final int DEVICE_ID_MAX = 64;
    /** device_name 列宽（VARCHAR(100)）。 */
    static final int DEVICE_NAME_MAX = 100;
    /** refresh 原文 256bit（base64url 43 字符）。 */
    static final int REFRESH_BYTES = 32;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final AuthTokenStore tokenStore;
    private final UserRepository userRepository;
    private final AccessTokenCodec accessTokenCodec;
    private final Clock clock;

    public AuthTokenExe(AuthTokenStore tokenStore, UserRepository userRepository,
                        AccessTokenCodec accessTokenCodec, Clock clock) {
        this.tokenStore = tokenStore;
        this.userRepository = userRepository;
        this.accessTokenCodec = accessTokenCodec;
        this.clock = clock;
    }

    /** 登录落 pair：账号须存在且 ACTIVE（凭证错在统一登录链已 AUTH-004 401）。 */
    public TokenPairVO login(long userId, String deviceId, String deviceName) {
        String did = requireDeviceId(deviceId);
        if (!userRepository.findById(userId)
                .map(u -> "ACTIVE".equals(u.getStatus()))
                .orElse(false)) {
            throw AuthTokenErrors.loginInvalid();
        }
        String name = normalizeDeviceName(deviceName);
        String raw = newRefreshToken();
        Instant now = Instant.now(clock);
        AuthTokenEntity entity = tokenStore.findByUserIdAndDeviceId(userId, did)
                .map(existing -> existing.rotate(sha256Hex(raw), name, now))
                .orElseGet(() -> new AuthTokenEntity(userId, did, name, sha256Hex(raw), now));
        tokenStore.save(entity);
        return pair(userId, did, raw);
    }

    /** 轮换：hash 比对 ACTIVE → 原行覆盖新 pair；不匹配/重放/已吊销 → AUTH-TOKEN-04 401。 */
    public TokenPairVO refresh(String deviceId, String rawRefresh) {
        String did = requireDeviceId(deviceId);
        if (rawRefresh == null || rawRefresh.isBlank()) {
            throw AuthTokenErrors.schemaInvalid("refresh_token", "必填字段缺失");
        }
        AuthTokenEntity row = tokenStore.findByRefreshTokenHash(sha256Hex(rawRefresh.trim()))
                .filter(e -> did.equals(e.getDeviceId()))
                .filter(e -> AuthTokenEntity.STATUS_ACTIVE.equals(e.getStatus()))
                .orElseThrow(AuthTokenErrors::refreshInvalid);
        String raw = newRefreshToken();
        row.rotate(sha256Hex(raw), null, Instant.now(clock));
        tokenStore.save(row);
        return pair(row.getUserId(), did, raw);
    }

    /** 吊销：deviceId 空 = 全部设备；返回置 REVOKED 的行数（已吊销行不重复计）。 */
    public int revoke(long userId, String deviceId) {
        List<AuthTokenEntity> rows = deviceId == null || deviceId.isBlank()
                ? tokenStore.findByUserId(userId)
                : tokenStore.findByUserIdAndDeviceId(userId, deviceId).map(List::of).orElse(List.of());
        int revoked = 0;
        for (AuthTokenEntity row : rows) {
            if (!AuthTokenEntity.STATUS_REVOKED.equals(row.getStatus())) {
                tokenStore.save(row.markRevoked());
                revoked++;
            }
        }
        return revoked;
    }

    /** 用户设备清单（设备维度，凭据 hash 不回显）。 */
    public List<AuthDeviceVO> devices(long userId) {
        return tokenStore.findByUserId(userId).stream()
                .map(e -> new AuthDeviceVO(e.getDeviceId(), e.getDeviceName(), e.getStatus(),
                        e.getLastSeenAt(), e.getCreatedAt()))
                .toList();
    }

    private TokenPairVO pair(long userId, String deviceId, String rawRefresh) {
        return new TokenPairVO(accessTokenCodec.issue(userId, deviceId), rawRefresh,
                TokenPairVO.TOKEN_TYPE_BEARER, AccessTokenCodec.ACCESS_TTL_SECONDS, deviceId);
    }

    /** device_id fail-closed：必填 + 列宽内（trim 后校验，SafeEcho 净化回显）。 */
    private static String requireDeviceId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw AuthTokenErrors.schemaInvalid("device_id", "必填字段缺失");
        }
        String did = raw.trim();
        if (did.length() > DEVICE_ID_MAX) {
            throw AuthTokenErrors.schemaInvalid("device_id",
                    "超长（>" + DEVICE_ID_MAX + "）");
        }
        return did;
    }

    private static String normalizeDeviceName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String name = raw.trim();
        if (name.length() > DEVICE_NAME_MAX) {
            throw AuthTokenErrors.schemaInvalid("device_name",
                    "超长（>" + DEVICE_NAME_MAX + "）");
        }
        return name;
    }

    private static String newRefreshToken() {
        byte[] bytes = new byte[REFRESH_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** refresh 原文 → SHA-256 hex（CHAR(64) 列；原文不落库）。 */
    static String sha256Hex(String raw) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("refresh token hash failed", e);
        }
    }
}
