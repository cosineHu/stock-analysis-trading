package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * App 推送注册命令（POST /api/devices/register，M10a 票02）：platform/channel
 * 白名单校验（DeviceExe），token 为聚合推送通道的设备 registration id。
 * snake 契约键经 {@code @JsonProperty} 显式映射（AGENTS.md 口径，反序列化同规则）。
 */
public record DeviceRegisterCmd(
        String platform,
        String channel,
        String token,
        @JsonProperty("app_version") String appVersion) {
}
