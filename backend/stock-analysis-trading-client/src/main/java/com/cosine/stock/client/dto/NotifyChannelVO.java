package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * 推送渠道视图（票17）：config 已剔除敏感字段（仅剩非敏感字段 + secret_ref），
 * 敏感子集有无以 hasSecret 表达，绝无明文密钥（AC2）。
 *
 * <p><b>M110 契约键修正</b>：本 record 原样输出 camelCase（channelType/hasSecret/
 * updatedAt）——Jackson3 按 accessor 名序列化，不加注解即偏离 snake 契约
 * （AGENTS.md 首条工程约定）。移动端 {@code api/notify.ts} 按 snake 读，三个字段
 * 全部读成 undefined（渠道类型显示空、含密钥标记永不出现、订阅时间 Invalid Date）。
 * 现按契约显式映射为 snake；{@code static guard scripts/dev/check-contract-camel.py}
 * 防同类回潮。
 */
public record NotifyChannelVO(Long id,
                              String name,
                              @JsonProperty("channel_type") String channelType,
                              String config,
                              boolean enabled,
                              @JsonProperty("has_secret") boolean hasSecret,
                              @JsonProperty("updated_at") Instant updatedAt) {
}