package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * App 推送注册视图（M10a 票02）：registration id 不回显（投递标识无回读收益，
 * 与 V30 PushSubscriptionVO 密钥材料不回显同口径）。snake 契约键经
 * {@code @JsonProperty} 显式映射。
 */
public record DeviceTokenVO(
        @JsonProperty("device_row_id") Long id,
        String platform,
        String channel,
        @JsonProperty("app_version") String appVersion,
        String status,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("updated_at") Instant updatedAt) {
}
