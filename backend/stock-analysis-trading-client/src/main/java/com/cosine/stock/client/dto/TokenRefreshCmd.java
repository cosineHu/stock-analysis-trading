package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * refresh 轮换命令（POST /api/auth/token/refresh，M10a 票01）：hash 比对 ACTIVE 后
 * 原行覆盖新 pair（旧 refresh 立即失配 = 防重放）。
 */
public record TokenRefreshCmd(
        @JsonProperty("device_id") String deviceId,
        @JsonProperty("refresh_token") String refreshToken) {
}
