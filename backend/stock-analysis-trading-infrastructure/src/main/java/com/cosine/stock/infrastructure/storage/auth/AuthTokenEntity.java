package com.cosine.stock.infrastructure.storage.auth;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * App 端 token 认证设备行（auth_tokens，V31，M10a 票01）：per-user 每台设备一行
 * （UNIQUE(user_id, device_id)）。本表只承载 refresh 凭据面——access 是无状态 JWT
 * （{@code AccessTokenCodec}），Bearer 过滤器逐请求核对行 ACTIVE 状态使吊销即刻生效。
 * refresh_token_hash 为原文 SHA-256 十六进制，原文绝不落库（§9.4）。
 */
@Table("auth_tokens")
public class AuthTokenEntity {

    /** 行状态机（V31 CHECK 约束同集）。 */
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ROTATED = "ROTATED";
    public static final String STATUS_REVOKED = "REVOKED";

    @Id
    private Long id;
    private Long userId;
    /** 客户端自产设备标识（ANDROID_ID 等安装维度稳定串），user 内唯一。 */
    private String deviceId;
    private String deviceName;
    /** refresh 原文的 SHA-256 十六进制（64 字符）；原文不落库。 */
    private String refreshTokenHash;
    private String status;
    private Instant lastSeenAt;
    private Instant createdAt;

    public AuthTokenEntity(Long userId, String deviceId, String deviceName,
                           String refreshTokenHash, Instant lastSeenAt) {
        this.userId = userId;
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.refreshTokenHash = refreshTokenHash;
        this.status = STATUS_ACTIVE;
        this.lastSeenAt = lastSeenAt;
        this.createdAt = lastSeenAt;
    }

    @PersistenceCreator
    AuthTokenEntity(Long id, Long userId, String deviceId, String deviceName,
                    String refreshTokenHash, String status, Instant lastSeenAt, Instant createdAt) {
        this.id = id;
        this.userId = userId;
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.refreshTokenHash = refreshTokenHash;
        this.status = status;
        this.lastSeenAt = lastSeenAt;
        this.createdAt = createdAt;
    }

    /**
     * 轮换/重登录（原行覆盖写）：换新 refresh hash、状态回 ACTIVE、last_seen 前移。
     * UNIQUE(user_id, device_id) 决定轮换不另起新行（驻留 ROTATED 行会撞设备唯一键）——
     * 旧 refresh 经 hash 覆盖立即失配，防重放语义不变（AuthTokenExe javadoc 同述）。
     */
    public AuthTokenEntity rotate(String newRefreshTokenHash, String deviceName, Instant seenAt) {
        this.refreshTokenHash = newRefreshTokenHash;
        this.deviceName = deviceName != null ? deviceName : this.deviceName;
        this.status = STATUS_ACTIVE;
        this.lastSeenAt = seenAt;
        return this;
    }

    /** 吊销（单设备/全部）：REVOKED 后 refresh 与 Bearer access 双通道同断。 */
    public AuthTokenEntity markRevoked() {
        this.status = STATUS_REVOKED;
        return this;
    }

    /** Bearer 逐请求触碰（设备活跃度观测）。 */
    public AuthTokenEntity touch(Instant seenAt) {
        this.lastSeenAt = seenAt;
        return this;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public String getRefreshTokenHash() {
        return refreshTokenHash;
    }

    public String getStatus() {
        return status;
    }

    public Instant getLastSeenAt() {
        return lastSeenAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
