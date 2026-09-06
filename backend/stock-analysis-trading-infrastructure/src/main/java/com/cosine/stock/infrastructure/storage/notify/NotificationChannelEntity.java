package com.cosine.stock.infrastructure.storage.notify;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * 用户推送渠道（notification_channels，票17）。
 * config 为 JSONB（字符串形态存取，见 PersistenceConfig）：仅非敏感字段 + secret_ref ——
 * 敏感子集整体加密在 user_secrets（provider = 'notify-channel:{id}'），无明文密钥（AC2）。
 */
@Table("notification_channels")
public class NotificationChannelEntity {

    @Id
    private Long id;
    private Long userId;
    private String channelType;
    private String name;
    /** JSONB 列，字符串形态存取（同 AuditLog.detail / UserLlmConfigEntity.params） */
    private String config;
    private boolean enabled;
    private Instant createdAt;
    private Instant updatedAt;

    public NotificationChannelEntity(Long userId, String channelType, String name,
                                     String config, boolean enabled) {
        this.userId = userId;
        this.channelType = channelType;
        this.name = name;
        this.config = config;
        this.enabled = enabled;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    @PersistenceCreator
    NotificationChannelEntity(Long id, Long userId, String channelType, String name, String config,
                              boolean enabled, Instant createdAt, Instant updatedAt) {
        this.id = id;
        this.userId = userId;
        this.channelType = channelType;
        this.name = name;
        this.config = config;
        this.enabled = enabled;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    /** 更新业务字段（保留 id/createdAt 走 update；updatedAt 前移）。 */
    public NotificationChannelEntity applyUpdate(String channelType, String name,
                                                 String config, boolean enabled) {
        this.channelType = channelType;
        this.name = name;
        this.config = config;
        this.enabled = enabled;
        this.updatedAt = Instant.now();
        return this;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getChannelType() {
        return channelType;
    }

    public String getName() {
        return name;
    }

    public String getConfig() {
        return config;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
