package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 吊销命令（POST /api/auth/token/revoke，M10a 票01）：带 device_id 吊销单设备，
 * 空体/缺 device_id 吊销全部设备（Bearer 认证定归属）。
 */
public record TokenRevokeCmd(@JsonProperty("device_id") String deviceId) {
}
