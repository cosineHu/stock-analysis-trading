package com.cosine.stock.domain.backtest;

import java.util.List;
import java.util.Map;

/**
 * 回测统计块（移植 TSP {@code _calc_stats / _calc_independent_candidate_result /
 * _calc_portfolio_stats_from_values} 三套 stats dict 的并集，字段按来源路径填充）。
 *
 * <p>两条生产路径的 stats 形态不同（TSP 口径，golden 对拍以路径实际输出为准；
 * engine 层 stats 本身不含 mode 键，mode 由外层编排按语义附加）：
 * <ul>
 *   <li><b>independent（外层 mode=full 语义）</b>：mode/fullKind/nCandidates/nDays/medianReturn/
 *       avgDuration/returnDistribution 等候选执行统计；</li>
 *   <li><b>portfolio（外层 mode=position 语义）</b>：totalReturn/annualReturn/calmar/
 *       finalEquity/avgExposure/maxExposure/medianPnl/avgHoldingDays 等账户级统计。</li>
 * </ul>
 * 裁量：TSP stats 中的 {@code statistics_ms}（计时）与 {@code market_matrix_bytes}
 * （numpy 实现相关）不移植——非确定值，无法也不需要对拍。
 *
 * <p><b>构建纪律</b>：生产路径必须经 {@link #builder()} 按名设值；规范构造器参数多且
 * {@code Double/Long} 高度同型，位置传参极易错位，仅供测试与框架反射使用。
 *
 * @param execution        撮合拒绝计数（buy_suspended/buy_limit_up/buy_no_slot/
 *                         buy_cash/buy_lot_size/buy_same_day_reentry/buy_exposure/
 *                         sell_limit_down/pending_exit 等，键名与 TSP 一致）
 * @param mcMaxddP50       蒙卡最大回撤中位场景（逐笔收益自助重抽样；样本 &lt; 3 时 null）
 * @param mcMaxddP95       蒙卡 95% 置信最坏场景（= 分布 5 分位，更负）
 * @param exitReasonStats  按退出原因分解（M16-P1 交易细分诊断；无成交空表）
 * @param maxConsecutiveLoss 最大连亏笔数（pnl_pct&lt;0 按退出日时序；无成交 0）
 * @param periodReturns    月度收益表（逐日净值差分月度复利；portfolio=账户净值、
 *                         independent=样本收益曲线，语义随 mode）
 * @param drawdownSegments 回撤区间列表（峰谷/恢复日/深度；未恢复段 recovery=null）
 * @param benchmark        基准族指标（M16-P2；仅 portfolio 模式填充，独立模式 null
 *                         ——样本收益曲线上算 beta 是臆造精度）
 */
public record SimStats(
        String mode,
        String fullKind,
        String error,
        Long nCandidates,
        Long nTrades,
        Long nDays,
        Double avgDailyCandidates,
        Double avgReturn,
        Double medianReturn,
        Double winRate,
        Double profitFactor,
        Double best,
        Double worst,
        Double avgDuration,
        Double totalReturn,
        Double annualReturn,
        Double maxDrawdown,
        Double sharpe,
        Double sortino,
        Double calmar,
        Double avgPnl,
        Double avgWin,
        Double avgLoss,
        Double medianPnl,
        Double avgHoldingDays,
        Double finalEquity,
        Double initialCapital,
        Double avgExposure,
        Double maxExposure,
        Double mcMaxddP50,
        Double mcMaxddP95,
        Long pendingExitPositions,
        List<Integer> marketMatrixShape,
        Map<String, Long> execution,
        List<ReturnBin> returnDistribution,
        List<ExitReasonStat> exitReasonStats,
        Long maxConsecutiveLoss,
        List<PeriodReturn> periodReturns,
        List<DrawdownSegment> drawdownSegments,
        BenchmarkMetrics benchmark) {

    /** 收益分布直方格（independent 路径 include_return_distribution 开启时产出）。 */
    public record ReturnBin(String range, long count, double ratio) {
    }

    /** 退出原因分解行（M16-P1）：reason ∈ {@link ExitReasons} 七值。 */
    public record ExitReasonStat(String reason, long count, Double winRate,
                                 Double totalPnlAmount, Double avgPnlPct) {
    }

    /** 月度收益行：period 形如 2026-01；return_pct 月内复利（4 位取整）。 */
    public record PeriodReturn(String period, Double returnPct) {
    }

    /** 回撤区间行：recoveryDate=null 表示期末仍未恢复（如实，不补假恢复日）。 */
    public record DrawdownSegment(String peakDate, String troughDate, String recoveryDate,
                                  Double depthPct) {
    }

    /**
     * 基准族指标（M16-P2）：benchmarkReturn/excessReturn 为区间口径；
     * beta/trackingError/informationRatio 为逐日收益口径年化（252）。
     * 对齐日数 &lt; 20 → 五项全 null，coverageDays 如实。
     */
    public record BenchmarkMetrics(Double benchmarkReturn, Double excessReturn, Double beta,
                                   Double trackingError, Double informationRatio,
                                   int coverageDays) {
    }

    /** 缺省 null 的构建器——三套 stats dict 形态各异，避免 35 参位错。 */
    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String mode;
        private String fullKind;
        private String error;
        private Long nCandidates;
        private Long nTrades;
        private Long nDays;
        private Double avgDailyCandidates;
        private Double avgReturn;
        private Double medianReturn;
        private Double winRate;
        private Double profitFactor;
        private Double best;
        private Double worst;
        private Double avgDuration;
        private Double totalReturn;
        private Double annualReturn;
        private Double maxDrawdown;
        private Double sharpe;
        private Double sortino;
        private Double calmar;
        private Double avgPnl;
        private Double avgWin;
        private Double avgLoss;
        private Double medianPnl;
        private Double avgHoldingDays;
        private Double finalEquity;
        private Double initialCapital;
        private Double avgExposure;
        private Double maxExposure;
        private Double mcMaxddP50;
        private Double mcMaxddP95;
        private Long pendingExitPositions;
        private List<Integer> marketMatrixShape;
        private Map<String, Long> execution;
        private List<ReturnBin> returnDistribution;
        private List<ExitReasonStat> exitReasonStats;
        private Long maxConsecutiveLoss;
        private List<PeriodReturn> periodReturns;
        private List<DrawdownSegment> drawdownSegments;
        private BenchmarkMetrics benchmark;

        public Builder mode(String mode) {
            this.mode = mode;
            return this;
        }

        public Builder fullKind(String fullKind) {
            this.fullKind = fullKind;
            return this;
        }

        public Builder error(String error) {
            this.error = error;
            return this;
        }

        public Builder nCandidates(Long nCandidates) {
            this.nCandidates = nCandidates;
            return this;
        }

        public Builder nTrades(Long nTrades) {
            this.nTrades = nTrades;
            return this;
        }

        public Builder nDays(Long nDays) {
            this.nDays = nDays;
            return this;
        }

        public Builder avgDailyCandidates(Double avgDailyCandidates) {
            this.avgDailyCandidates = avgDailyCandidates;
            return this;
        }

        public Builder avgReturn(Double avgReturn) {
            this.avgReturn = avgReturn;
            return this;
        }

        public Builder medianReturn(Double medianReturn) {
            this.medianReturn = medianReturn;
            return this;
        }

        public Builder winRate(Double winRate) {
            this.winRate = winRate;
            return this;
        }

        public Builder profitFactor(Double profitFactor) {
            this.profitFactor = profitFactor;
            return this;
        }

        public Builder best(Double best) {
            this.best = best;
            return this;
        }

        public Builder worst(Double worst) {
            this.worst = worst;
            return this;
        }

        public Builder avgDuration(Double avgDuration) {
            this.avgDuration = avgDuration;
            return this;
        }

        public Builder totalReturn(Double totalReturn) {
            this.totalReturn = totalReturn;
            return this;
        }

        public Builder annualReturn(Double annualReturn) {
            this.annualReturn = annualReturn;
            return this;
        }

        public Builder maxDrawdown(Double maxDrawdown) {
            this.maxDrawdown = maxDrawdown;
            return this;
        }

        public Builder sharpe(Double sharpe) {
            this.sharpe = sharpe;
            return this;
        }

        public Builder sortino(Double sortino) {
            this.sortino = sortino;
            return this;
        }

        public Builder calmar(Double calmar) {
            this.calmar = calmar;
            return this;
        }

        public Builder avgPnl(Double avgPnl) {
            this.avgPnl = avgPnl;
            return this;
        }

        public Builder avgWin(Double avgWin) {
            this.avgWin = avgWin;
            return this;
        }

        public Builder avgLoss(Double avgLoss) {
            this.avgLoss = avgLoss;
            return this;
        }

        public Builder medianPnl(Double medianPnl) {
            this.medianPnl = medianPnl;
            return this;
        }

        public Builder avgHoldingDays(Double avgHoldingDays) {
            this.avgHoldingDays = avgHoldingDays;
            return this;
        }

        public Builder finalEquity(Double finalEquity) {
            this.finalEquity = finalEquity;
            return this;
        }

        public Builder initialCapital(Double initialCapital) {
            this.initialCapital = initialCapital;
            return this;
        }

        public Builder avgExposure(Double avgExposure) {
            this.avgExposure = avgExposure;
            return this;
        }

        public Builder maxExposure(Double maxExposure) {
            this.maxExposure = maxExposure;
            return this;
        }

        public Builder mcMaxdd(Double mcMaxddP50, Double mcMaxddP95) {
            this.mcMaxddP50 = mcMaxddP50;
            this.mcMaxddP95 = mcMaxddP95;
            return this;
        }

        public Builder pendingExitPositions(Long pendingExitPositions) {
            this.pendingExitPositions = pendingExitPositions;
            return this;
        }

        public Builder marketMatrixShape(List<Integer> marketMatrixShape) {
            this.marketMatrixShape = marketMatrixShape;
            return this;
        }

        public Builder execution(Map<String, Long> execution) {
            this.execution = execution;
            return this;
        }

        public Builder returnDistribution(List<ReturnBin> returnDistribution) {
            this.returnDistribution = returnDistribution;
            return this;
        }

        public Builder exitReasonStats(List<ExitReasonStat> exitReasonStats) {
            this.exitReasonStats = exitReasonStats;
            return this;
        }

        public Builder maxConsecutiveLoss(Long maxConsecutiveLoss) {
            this.maxConsecutiveLoss = maxConsecutiveLoss;
            return this;
        }

        public Builder periodReturns(List<PeriodReturn> periodReturns) {
            this.periodReturns = periodReturns;
            return this;
        }

        public Builder drawdownSegments(List<DrawdownSegment> drawdownSegments) {
            this.drawdownSegments = drawdownSegments;
            return this;
        }

        public Builder benchmark(BenchmarkMetrics benchmark) {
            this.benchmark = benchmark;
            return this;
        }

        public SimStats build() {
            return new SimStats(mode, fullKind, error, nCandidates, nTrades, nDays,
                    avgDailyCandidates, avgReturn, medianReturn, winRate, profitFactor,
                    best, worst, avgDuration, totalReturn, annualReturn, maxDrawdown,
                    sharpe, sortino, calmar, avgPnl, avgWin, avgLoss, medianPnl,
                    avgHoldingDays, finalEquity, initialCapital, avgExposure, maxExposure,
                    mcMaxddP50, mcMaxddP95, pendingExitPositions, marketMatrixShape,
                    execution, returnDistribution, exitReasonStats, maxConsecutiveLoss,
                    periodReturns, drawdownSegments, benchmark);
        }
    }
}
