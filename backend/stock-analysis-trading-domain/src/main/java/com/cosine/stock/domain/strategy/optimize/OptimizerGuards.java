package com.cosine.stock.domain.strategy.optimize;

import java.util.Set;

/**
 * 优化/验证共享护栏（§四十三，上游 guards.py 逐语义移植）：主目标白名单与
 * 最小交易数门槛，稳健优化（RobustOptimizer）与滚动样本外检验（WalkForward）
 * 共用。max_drawdown / mc_maxdd_* 为负值，最大化其带符号值 = 回撤越小越好。
 */
public final class OptimizerGuards {

    /** 可作主目标的指标：方向语义明确、跨参数组可比、不随交易数退化。 */
    public static final Set<String> PRIMARY_OBJECTIVES = Set.of(
            "sortino", "sharpe", "calmar",
            "annual_return", "total_return", "profit_factor",
            "max_drawdown", "mc_maxdd_p50", "mc_maxdd_p95",
            "avg_pnl", "median_pnl");

    /** 退化目标：交易数少时可被运气推到极端，只作展示列/约束，不得作主排名目标。 */
    public static final Set<String> DEGENERATE_OBJECTIVES = Set.of(
            "win_rate", "avg_holding_days", "n_trades");

    private OptimizerGuards() {
    }

    /** 主目标必须在白名单内，否则抛（端点转 400）。 */
    public static void validatePrimaryObjective(String objective) {
        if (!PRIMARY_OBJECTIVES.contains(objective)) {
            throw new IllegalArgumentException(
                    "'" + objective + "' 不适合作稳健优化的主目标 (交易数少时会退化); "
                            + "可选: " + PRIMARY_OBJECTIVES.stream().sorted());
        }
    }

    /**
     * 最小交易数门槛：{@code nTrades} 达标才有效；{@code minTrades <= 0} 关闭。
     * null 按不达标处理（fail-closed：宁可误杀也不让无交易组合登顶）。
     */
    public static boolean tradesOk(Long nTrades, int minTrades) {
        if (minTrades <= 0) {
            return true;
        }
        return nTrades != null && nTrades >= minTrades;
    }
}
