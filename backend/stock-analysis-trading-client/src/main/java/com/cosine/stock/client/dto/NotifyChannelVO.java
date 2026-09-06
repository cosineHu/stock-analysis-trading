package com.cosine.stock.client.dto;

import java.time.Instant;

/**
 * 推送渠道视图（票17）：config 已剔除敏感字段（仅剩非敏感字段 + secret_ref），
 * 敏感子集有无以 hasSecret 表达，绝无明文密钥（AC2）。
 */
public record NotifyChannelVO(Long id,
                              String name,
                              String channelType,
                              String config,
                              boolean enabled,
                              boolean hasSecret,
                              Instant updatedAt) {
}
