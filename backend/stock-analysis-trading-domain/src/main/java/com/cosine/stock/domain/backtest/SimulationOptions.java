package com.cosine.stock.domain.backtest;

/**
 * 昂贵产物的物化开关（移植 TSP {@code SimulationOptions} frozen dataclass）。
 *
 * <p>只控制结果组装与区间端点语义，不改变日内撮合口径：净值/回撤曲线、逐笔交易、
 * per-symbol 统计、蒙卡与收益分布在开关关闭时以空集合/null 呈现，但统计数值仍按
 * 全量交易计算。
 *
 * <p><b>liquidateAtEnd（本仓新增语义，TSP 无此开关——声明）</b>：区间末日是否强制
 * 平仓（TSP {@code reason="end"} 出场，回测报表口径）。默认 true 保持移植语义不变；
 * 置 false 时末日按「连续持仓 interior 日」处理（不产生 end 强平逐笔、末日允许开仓），
 * 供注册跟踪（票09）每日增量口径使用——跟踪记「发生了什么」而非报表清仓，
 * 使「逐日全区间重跑的当日点」与一次性全区间回测的 interior 点严格逐值一致
 * （否则末日强平费用会污染当日净值，口径一致性验收不可达）。
 *
 * @param includeMonteCarlo     蒙卡回撤分位物化开关
 * @param includeCurves         净值/回撤曲线物化开关
 * @param includeTrades         逐笔交易物化开关
 * @param includePerSymbolStats per-symbol 统计物化开关
 * @param includeReturnDistribution 收益分布物化开关
 * @param liquidateAtEnd        区间末日强平开关（默认 true = TSP 口径）
 */
public record SimulationOptions(
        boolean includeMonteCarlo,
        boolean includeCurves,
        boolean includeTrades,
        boolean includePerSymbolStats,
        boolean includeReturnDistribution,
        boolean liquidateAtEnd) {

    /** TSP 默认：全量物化 + 末日强平（移植口径）。 */
    public static final SimulationOptions DEFAULT = new SimulationOptions(
            true, true, true, true, true);

    /** TSP 五参形态（liquidateAtEnd=true），既有调用点兼容。 */
    public SimulationOptions(boolean includeMonteCarlo, boolean includeCurves,
                             boolean includeTrades, boolean includePerSymbolStats,
                             boolean includeReturnDistribution) {
        this(includeMonteCarlo, includeCurves, includeTrades, includePerSymbolStats,
                includeReturnDistribution, true);
    }

    /** liquidateAtEnd 覆写（默认值上的单开关派生）。 */
    public SimulationOptions withLiquidateAtEnd(boolean liquidateAtEnd) {
        return new SimulationOptions(includeMonteCarlo, includeCurves, includeTrades,
                includePerSymbolStats, includeReturnDistribution, liquidateAtEnd);
    }
}
