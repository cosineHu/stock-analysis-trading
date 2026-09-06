package com.cosine.stock.client.dto;

import java.time.Instant;

/**
 * LLM 配置视图（票16）：apiKey 永远以掩码形态出现（sk-***abc），不足 8 位回 ***。
 */
public record LlmConfigVO(Long id,
                          String name,
                          String providerType,
                          String baseUrl,
                          String modelName,
                          String params,
                          String purpose,
                          boolean enabled,
                          boolean isDefault,
                          String maskedApiKey,
                          Instant updatedAt) {
}
