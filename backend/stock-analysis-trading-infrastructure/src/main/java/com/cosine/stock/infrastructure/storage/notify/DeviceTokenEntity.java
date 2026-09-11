package com.cosine.stock.infrastructure.storage.notify;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * App 推送注册行（device_tokens，V31，M10a 票02）：per-user 每平台通道一行
 * （UNIQUE(user_id, platform, channel)，重复注册幂等 upsert 覆盖 token/app_version）。
 * token 为聚合推送通道（极光，M10b 实接）的设备 registration id——公开投递标识、
 * 丢即重注册，不入 user_secrets 加密面（V30 push_subscriptions 同口径）。
 */
@Table("device_tokens")
public class DeviceTokenEntity {

    public static final String STATUS_ACTIVE = "ACTIVE";

    @Id
    private Long id;
    private Long userId;
    /** android / ios（M10a Android 先行，白名单见 DeviceExe）。 */
    private String platform;
    /** 推送通道标识（jpush 聚合；与 notify 渠道类型 ChannelType 是两个维度）。 */
    private String channel;
    private String token;
    private String appVersion;
    private String status;
    private Instant createdAt;
    private Instant updatedAt;

    public DeviceTokenEntity(Long userId, String platform, String channel,
                             String token, String appVersion, Instant now) {
        this.userId = userId;
        this.platform = platform;
        this.channel = channel;
        this.token = token;
        this.appVersion = appVersion;
        this.status = STATUS_ACTIVE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PersistenceCreator
    DeviceTokenEntity(Long id, Long userId, String platform, String channel, String token,
                      String appVersion, String status, Instant createdAt, Instant updatedAt) {
        this.id = id;
        this.userId = userId;
        this.platform = platform;
        this.channel = channel;
        this.token = token;
        this.appVersion = appVersion;
        this.status = status;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    /** 重复注册覆盖写（token 刷新/app_version 升级；status 回 ACTIVE）。 */
    public DeviceTokenEntity overwrite(String token, String appVersion, Instant now) {
        this.token = token;
        this.appVersion = appVersion;
        this.status = STATUS_ACTIVE;
        this.updatedAt = now;
        return this;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getPlatform() {
        return platform;
    }

    public String getChannel() {
        return channel;
    }

    public String getToken() {
        return token;
    }

    public String getAppVersion() {
        return appVersion;
    }

    public String getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
