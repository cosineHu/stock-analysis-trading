package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * token 认证设备视图（GET /api/auth/token/devices，M10a 票01）：refresh 凭据 hash
 * 与任何密钥材料不回显（§9.4）。snake 契约键经 {@code @JsonProperty} 显式映射。
 */
public record AuthDeviceVO(
        @JsonProperty("device_id") String deviceId,
        @JsonProperty("device_name") String deviceName,
        String status,
        @JsonProperty("last_seen_at") Instant lastSeenAt,
        @JsonProperty("created_at") Instant createdAt) {
}
