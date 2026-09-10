package com.cosine.stock.client.dto;

import java.time.Instant;

/**
 * Web Push 订阅视图（票 M9-06）：只回 id/endpoint/createdAt——p256dh/auth 为投递
 * 密钥材料，回显无收益且扩大拷贝面，不外泄。
 */
public record PushSubscriptionVO(Long id, String endpoint, Instant createdAt) {
}
