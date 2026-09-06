package com.cosine.stock.domain.data;

/**
 * 数据集枚举（ADR-0003 双主源能力路由矩阵的横轴）。
 * 每个数据集经 {@link ProviderRouting} 解析到 provider 选择。
 */
public enum DataSet {
    DAILY_KLINE,
    SNAPSHOT,
    MINUTE_KLINE,
    DEPTH5,
    ADJ_FACTOR,
    FINANCIALS,
    VALUATION,
    THS_INDEX,
    AUCTION,
    HOT_RANK,
    LIMIT_POOL,
    ANOMALY_REASON,
    FUND,
    MARKET_DUMP
}
