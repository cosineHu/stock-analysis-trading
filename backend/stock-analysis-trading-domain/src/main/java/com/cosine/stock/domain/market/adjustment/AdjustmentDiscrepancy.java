package com.cosine.stock.domain.market.adjustment;

import java.time.LocalDate;

/**
 * 双源复权因子差异（票14 数据质量闸门）。
 * diffBps 以 fuyao 因子为基准（主基准口径）：|f−t|/f × 10000。
 * exceeds=true 时产生告警事件（audit + 差异查询端点）；
 * false 为阈值内差异——静默记录但可查来源（同样可查，仅不告警）。
 */
public record AdjustmentDiscrepancy(
        String symbol,
        LocalDate exDate,
        Double fuyaoFactor,
        Double tickflowFactor,
        double diffBps,
        boolean exceeds) {
}
