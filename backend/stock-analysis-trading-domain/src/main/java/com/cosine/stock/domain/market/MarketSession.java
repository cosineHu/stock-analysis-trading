package com.cosine.stock.domain.market;

/**
 * A 股市场时段（北京时间 UTC+8，无夏令时）。
 */
public enum MarketSession {
    PRE_MARKET,
    CONTINUOUS_MORNING,
    LUNCH_BREAK,
    CONTINUOUS_AFTERNOON,
    AFTER_CLOSE
}
