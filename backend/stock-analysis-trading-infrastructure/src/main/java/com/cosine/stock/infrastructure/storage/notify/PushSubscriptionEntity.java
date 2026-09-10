package com.cosine.stock.infrastructure.storage.notify;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * 浏览器 Web Push 订阅（push_subscriptions，票 M9-06）：一台设备一行，
 * UNIQUE(endpoint) 幂等 upsert（V30）。p256dh/auth 为浏览器交付的 RFC 8291
 * 密钥材料（base64url，公开密钥性质、丢即重订阅），不入 user_secrets 加密面。
 */
@Table("push_subscriptions")
public class PushSubscriptionEntity {

    @Id
    private Long id;
    private Long userId;
    /** RFC 8030 推送服务投递地址（https）。 */
    private String endpoint;
    /** 浏览器 ECDH P-256 公钥（65B 未压缩点的 base64url）。 */
    private String p256dh;
    /** 认证密钥（16B 的 base64url）。 */
    private String auth;
    private Instant createdAt;

    public PushSubscriptionEntity(Long userId, String endpoint, String p256dh, String auth) {
        this.userId = userId;
        this.endpoint = endpoint;
        this.p256dh = p256dh;
        this.auth = auth;
        this.createdAt = Instant.now();
    }

    @PersistenceCreator
    PushSubscriptionEntity(Long id, Long userId, String endpoint, String p256dh,
                           String auth, Instant createdAt) {
        this.id = id;
        this.userId = userId;
        this.endpoint = endpoint;
        this.p256dh = p256dh;
        this.auth = auth;
        this.createdAt = createdAt;
    }

    /** 归属转移（同设备换账号重新 subscribe）：endpoint 唯一，user_id/密钥覆盖写。 */
    public PushSubscriptionEntity reassign(Long userId, String p256dh, String auth) {
        this.userId = userId;
        this.p256dh = p256dh;
        this.auth = auth;
        return this;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public String getP256dh() {
        return p256dh;
    }

    public String getAuth() {
        return auth;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
