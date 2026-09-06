package com.cosine.stock.domain.market.adjustment;

import java.time.LocalDate;

/**
 * 单次除权除息事件（票14 双源归一后的统一形状）。
 *
 * <p>字段口径（fuyao corporate-actions 契约）：
 * <ul>
 *   <li>{@code dividendPerShare}：每股现金分红（税前）；</li>
 *   <li>{@code perShareBonus}：每股送股/转增率（0.3 = 10 送 3）；</li>
 *   <li>{@code allotmentRatio}/{@code allotmentPrice}：配股比例/配股价（可空——非配股事件）；</li>
 *   <li>{@code exFactor}：该事件的<b>单事件</b>复权因子（pre/post 比值，非累积）。
 *       TickFlow 来源为上游原始值；fuyao 来源为由 {@link ForwardAdjustmentCalculator}
 *       交易所公式推导后回填的值；无法推导（如缺前收盘）时为 null。</li>
 * </ul>
 * TickFlow 不披露分红/送配成分，其事件成分字段为 0/null，仅 exFactor 有效。
 */
public record AdjustmentEvent(
        String symbol,
        LocalDate exDate,
        AdjustmentSource source,
        double dividendPerShare,
        double perShareBonus,
        Double allotmentRatio,
        Double allotmentPrice,
        Double exFactor) {

    public AdjustmentEvent {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("symbol is required");
        }
        if (exDate == null) {
            throw new IllegalArgumentException("exDate is required");
        }
        if (source == null) {
            throw new IllegalArgumentException("source is required");
        }
    }

    /** 以既有成分换源/补因子的复制构造（合并时 fuyao 主基准口径保留）。 */
    public AdjustmentEvent withSource(AdjustmentSource newSource, Double newFactor) {
        return new AdjustmentEvent(symbol, exDate, newSource,
                dividendPerShare, perShareBonus, allotmentRatio, allotmentPrice, newFactor);
    }
}
