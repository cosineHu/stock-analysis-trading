package com.cosine.stock.client.dto;

import java.util.Map;

/**
 * 推送渠道创建/更新命令（票17）。config 为扁平 JSON 对象（标量值）：
 * 敏感字段（feishu secret / smtp password / 通用 webhook 头密钥）以内出现在 config 里，
 * 服务端抽取后整体加密入 user_secrets（provider = notify-channel:{id}），
 * 库内 config 只留 secret_ref 引用 + 非敏感字段。schema 由领域枚举 fail-closed 校验。
 */
public record NotifyChannelCmd(String name,
                               String channelType,
                               Map<String, Object> config,
                               Boolean enabled) {
}
