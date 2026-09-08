package com.cosine.stock.domain.backtest;

/**
 * 昂贵产物的物化开关（移植 TSP {@code SimulationOptions} frozen dataclass）。
 *
 * <p>只控制结果组装，不改变撮合语义：净值/回撤曲线、逐笔交易、per-symbol 统计、
 * 蒙卡与收益分布在开关关闭时以空集合/null 呈现，但统计数值仍按全量交易计算。
 */
public record SimulationOptions(
        boolean includeMonteCarlo,
        boolean includeCurves,
        boolean includeTrades,
        boolean includePerSymbolStats,
        boolean includeReturnDistribution) {

    /** TSP 默认：全量物化。 */
    public static final SimulationOptions DEFAULT =
            new SimulationOptions(true, true, true, true, true);
}
