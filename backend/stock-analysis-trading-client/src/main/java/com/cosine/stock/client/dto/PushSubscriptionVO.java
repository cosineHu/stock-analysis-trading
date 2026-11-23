package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * Web Push 订阅视图（票 M9-06）：只回 id/endpoint/createdAt——p256dh/auth 为投递
 * 密钥材料，回显无收益且扩大拷贝面，不外泄。
 *
 * <p><b>M110</b>：{@code createdAt} 原是组件名 → wire 出 camelCase，与全仓 snake
 * 契约不一致（移动端 {@code api/push.ts} 同批改为 snake，两端一起对齐）。
 */
public record PushSubscriptionVO(Long id,
                                 String endpoint,
                                 @JsonProperty("created_at") Instant createdAt) {
}