package com.cosine.stock.domain.backtest;

import java.util.List;

/**
 * 回测结果（移植 TSP {@code SimResult} dataclass）。
 *
 * <p>曲线/逐笔/per-symbol 统计受 {@link SimulationOptions} 开关控制（关闭时为空集合，
 * 不改变统计计算口径）。两条路径曲线形态不同：independent 为「样本收益曲线」
 * （等权 1.0 起步，仅 date/value/positions，无组合资金语义）；portfolio 为账户净值
 * （date/value/cash/positions/exposure）。
 */
public record SimResult(
        List<EquityPoint> equityCurve,
        List<DatedValue> drawdownCurve,
        List<TradeRecord> trades,
        List<SymbolStats> perSymbolStats,
        SimStats stats) {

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
}
