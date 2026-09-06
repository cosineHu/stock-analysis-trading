package com.cosine.stock.client.dto;

/**
 * LLM 配置创建/更新命令（票16）。apiKey 仅在写入时出现，响应永远只回掩码。
 * 所有字段可选传入 —— schema 校验由领域枚举 fail-closed 完成。
 */
public record LlmConfigCmd(String name,
                           String providerType,
                           String baseUrl,
                           String modelName,
                           String params,
                           String purpose,
                           Boolean enabled,
                           Boolean isDefault,
                           String apiKey) {
}
