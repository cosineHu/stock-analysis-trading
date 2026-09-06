package com.cosine.stock.client.dto;

import java.time.Instant;

/**
 * 数据源视图（票18）：capabilities 为 probe 回写的 JSONB 字符串（{valid,tier,capabilities[]}
 * 或 {valid:false,error}）；密钥只回掩码 + hasSecret，绝无明文（AC1）。
 */
public record DataSourceVO(Long id,
                           String name,
                           String provider,
                           String tier,
                           String capabilities,
                           boolean enabled,
                           boolean donated,
                           boolean hasSecret,
                           String maskedKey,
                           Instant updatedAt) {
}
