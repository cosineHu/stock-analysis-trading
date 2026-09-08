package com.cosine.stock.domain.backtest;

import java.util.List;

/**
 * 回测结果（移植 TSP {@code SimResult} dataclass）。
 *
 * <p>曲线/逐笔/per-symbol 统计受 {@link SimulationOptions} 开关控制（关闭时为空集合，
 * 不改变统计计算口径）。两条路径曲线形态不同：independent 为「样本收益曲线」
 * （等权 1.0 起步，仅 date/value/positions，无组合资金语义）；portfolio 为账户净值
 * （date/value/cash/positions/exposure）。
 *
 * <p><b>openPositions（本仓新增语义——声明）</b>：portfolio 路径在区间末日的
 * <b>未平仓持仓</b>（entry 序）。默认口径（{@code liquidateAtEnd=true}）下区间末可
 * 强平的持仓已全部强平，但末日卖出受阻（一字跌停/停牌 pending_exit）的持仓仍会
 * 留在 positions，故非恒空；{@code liquidateAtEnd=false}（注册跟踪增量口径）时
 * 承载「截至当日的真实持仓」——观察页当前持仓与逐日记账直接消费，无需从逐笔
 * 反推（受阻挂单等不在逐笔中的持仓由此可见）。independent 路径无组合资金语义，
 * 恒空。
 */
public record SimResult(
        List<EquityPoint> equityCurve,
        List<DatedValue> drawdownCurve,
        List<TradeRecord> trades,
        List<SymbolStats> perSymbolStats,
        SimStats stats,
        List<OpenPosition> openPositions) {

    /** TSP 五分量形态（openPositions 空），既有调用点兼容。 */
    public SimResult(List<EquityPoint> equityCurve, List<DatedValue> drawdownCurve,
                     List<TradeRecord> trades, List<SymbolStats> perSymbolStats,
                     SimStats stats) {
        this(equityCurve, drawdownCurve, trades, perSymbolStats, stats, List.of());
    }

    /** 净值曲线点（cash/exposure 仅 portfolio 路径填充）。 */
    public record EquityPoint(String date, double value, Double cash, Integer positions, Double exposure) {
    }

    /** 回撤曲线点。 */
    public record DatedValue(String date, double value) {
    }

    /** per-symbol 统计（按 total_return 降序，移植 _calc_per_symbol）。 */
    public record SymbolStats(String symbol, long nTrades, double totalReturn, double winRate,
                              double best, double worst) {
    }

    /**
     * 区间末日未平仓持仓（portfolio 路径）。字段与 {@link TradeRecord} 入场腿同口径
     * （pyRound 终值）；{@code holdDays} = 入场以来交易日数（含入场日）。
     */
    public record OpenPosition(String symbol, String name, String entryDate,
                               double entryPrice, double shares, double entryValue,
                               int holdDays) {
    }
}
