package com.cosine.stock.domain.market.adjustment;

import java.time.LocalDate;

/**
 * 落盘形态的单事件复权因子（TSP adj_factor 契约行）：
 * (symbol, trade_date=除权日, ex_factor=单事件 pre/post 比值)。
 * 累积链由读取侧构建（TSP pipeline._apply_adj_factor 同语义，票14 文档化）。
 */
public record AdjustmentFactor(String symbol, LocalDate tradeDate, double exFactor) {

    public AdjustmentFactor {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("symbol is required");
        }
        if (tradeDate == null) {
            throw new IllegalArgumentException("tradeDate is required");
        }
        if (!(exFactor > 0)) {
            throw new IllegalArgumentException("exFactor must be > 0: " + exFactor);
        }
    }
}
