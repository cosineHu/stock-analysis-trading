package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * token 登录命令（POST /api/auth/token/login，M10a 票01）：用户名密码走既有统一
 * 登录链（LoginQryExe，锁定/失败计数语义原样），device_id 为客户端自产设备标识
 * （ANDROID_ID 等，user 内唯一）。snake 契约键经 {@code @JsonProperty} 显式映射
 * （AGENTS.md 口径，反序列化同规则）。
 */
public record TokenLoginCmd(
        String username,
        String password,
        @JsonProperty("device_id") String deviceId,
        @JsonProperty("device_name") String deviceName) {
}
