package com.cosine.stock.domain.market;

/**
 * 交易日探针三态结论（移植自 TSP trading_day.py 的 True/False/None）。
 * UNKNOWN 表示维持周几近似 + 快照新鲜度判据兜底，不引入新依赖。
 */
public enum TradingDayVerdict {
    TRADING,
    NOT_TRADING,
    UNKNOWN
}
