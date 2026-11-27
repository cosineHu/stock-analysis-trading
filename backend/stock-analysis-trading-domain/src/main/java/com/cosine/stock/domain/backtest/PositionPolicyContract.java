package com.cosine.stock.domain.backtest;

import java.util.List;
import java.util.Map;

/**
 * 仓位策略契约（M152，上游 {@code tivelo_backtest/legacy/position_sizing.py} 同构
 * 移植）：组合模式在每个买入日调用一次 compute，用当日及以前的信息决定——
 *
 * <ul>
 *   <li>{@code weights}：当日候选之间的相对资金分配（引擎归一化，只看比例）；</li>
 *   <li>{@code budgetScale}：当日总买入预算的整体缩放（0~1，只缩不放——单仓上限/
 *       现金/敞口钳制仍在引擎侧）。</li>
 * </ul>
 *
 * <p>口径红线：ctx 只含当日及以前的信息（候选评分/最近收益/已平仓交易快照/组合
 * 状态），接口层面不存在未来数据入口；输出经 {@link #normalizeResult} 强校验
 * （长度=候选数、全有限值、和&gt;0、budgetScale∈(0,1]）——非法输出直接拒绝
 * （fail-closed），引擎运行期任何异常当日回退等权并计数（{@code
 * position_policy_fallback}），不中断整个回测。
 *
 * <p>本类零引擎依赖；定义面上游是用户 .py（设置页表单 + exec），本仓以 builtin
 * 参数化注册表等价承接（{@link BuiltinPositionPolicies}），用户自写 Python 面
 * 登记为实现偏差。
 */
public final class PositionPolicyContract {

    /** 契约版本（模拟盘将来复用同一契约；上游 API_VERSION 同位）。 */
    public static final int API_VERSION = 1;

    /** 已平仓交易快照数上限（上游 trades[-50:] 同位——只读历史防无界增长）。 */
    public static final int MAX_CLOSED_TRADES = 50;

    private PositionPolicyContract() {
    }

    /** 当日买入候选（按信号强度降序）。 */
    public record Candidate(String symbol, double score) {
    }

    /** 已平仓交易快照——只读历史，供胜率/盈亏比类规则使用。 */
    public record TradeSnapshot(String symbol, double pnlPct, int duration, String exitReason) {
    }

    /** 组合当日状态（买入评估时点）。 */
    public record PortfolioState(double cash, double equity, double drawdown,
                                 int openPositions) {
    }

    /**
     * compute 的唯一输入——全部为当日及以前的信息。{@code recentReturns} 仅含当日
     * 选中标的（60 日窗口、截止入场信号日）；{@code drawdown} ≤ 0，
     * {@code (equity - peak) / peak} 口径与引擎一致。
     */
    public record PositionSizingContext(List<Candidate> selected,
                                        Map<String, List<Double>> recentReturns,
                                        List<TradeSnapshot> closedTrades,
                                        PortfolioState portfolio,
                                        Map<String, Object> params) {
    }

    /** compute 的输出——引擎归一化 weights 并按 budgetScale 缩放总预算。 */
    public record PositionSizingResult(List<Double> weights, double budgetScale) {
    }

    /** 归一化输出：候选权重（和=1）+ 钳制后的预算缩放。 */
    public record Normalized(double[] weights, double budgetScale) {
    }

    /** compute 函数缝（{@code def compute(ctx) -> PositionSizingResult} 同位）。 */
    @FunctionalInterface
    public interface ComputeFn {
        PositionSizingResult compute(PositionSizingContext ctx) throws Exception;
    }

    /**
     * 校验并归一化 compute 输出；非法即抛 {@link IllegalArgumentException}（中文，
     * 面向用户）。weights 只取相对比例（归一化到和=1）；budgetScale 钳制到 (0,1]——
     * 只能缩预算，不能放大。
     */
    public static Normalized normalizeResult(PositionSizingResult result, int nSelected) {
        if (result == null) {
            throw new IllegalArgumentException("compute 必须返回 PositionSizingResult");
        }
        List<Double> raw = result.weights();
        if (raw == null || raw.size() != nSelected) {
            throw new IllegalArgumentException("weights 长度必须等于候选数 " + nSelected
                    + ", 得到 " + (raw == null ? "null" : raw.size()));
        }
        double[] values = new double[raw.size()];
        double total = 0.0;
        boolean anyNegative = false;
        for (int i = 0; i < raw.size(); i++) {
            Double weight = raw.get(i);
            if (weight == null || !Double.isFinite(weight)) {
                throw new IllegalArgumentException("weights[" + i + "] 不是有限值: " + weight);
            }
            if (weight < 0) {
                // 允许小负值出现于某些优化型输出, 归零后再归一, 不让负权重进资金分配
                anyNegative = true;
                values[i] = 0.0;
            } else {
                values[i] = weight;
            }
            total += values[i];
        }
        if (!(total > 0)) {
            throw new IllegalArgumentException("weights 的和必须大于 0, 当前合计 " + total);
        }
        if (anyNegative) {
            total = 0.0;
            for (double v : values) {
                total += v;
            }
            if (total <= 0) {
                throw new IllegalArgumentException("weights 去除负值后合计为 0");
            }
        }
        double scale = result.budgetScale();
        if (!Double.isFinite(scale) || scale <= 0) {
            throw new IllegalArgumentException("budget_scale 必须在 (0, 1], 得到 " + scale);
        }
        scale = Math.min(scale, 1.0);
        for (int i = 0; i < values.length; i++) {
            values[i] = values[i] / total;
        }
        return new Normalized(values, scale);
    }
}
