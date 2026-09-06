package com.cosine.stock.client.dto;

/**
 * 数据源创建/更新命令（票18）。apiKey 仅在写入时出现，响应永远只回掩码。
 * capabilities 不可手工写 —— 只能由 probe 端点按档位探测后回写。
 */
public record DataSourceCmd(String name,
                            String provider,
                            String tier,
                            String apiKey,
                            Boolean enabled) {
}
