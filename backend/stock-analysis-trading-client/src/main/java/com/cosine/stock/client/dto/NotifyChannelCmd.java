package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * 推送渠道创建/更新命令（票17）。config 为扁平 JSON 对象（标量值）：
 * 敏感字段（feishu secret / smtp password / 通用 webhook 头密钥）以内出现在 config 里，
 * 服务端抽取后整体加密入 user_secrets（provider = notify-channel:{id}），
 * 库内 config 只留 secret_ref 引用 + 非敏感字段。schema 由领域枚举 fail-closed 校验。
 *
 * <p><b>M110 请求键修正</b>：{@code channelType} 原为组件名，snake 请求体
 * （{@code channel_type}）反序列化成 null → NOTIFY-001「不支持的渠道类型: null」。
 * 现显式映射 snake。
 */
public record NotifyChannelCmd(String name,
                               @JsonProperty("channel_type") String channelType,
                               Map<String, Object> config,
                               Boolean enabled) {
}