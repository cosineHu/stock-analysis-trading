package com.cosine.stock.domain.backtest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 内置参数化仓位策略注册表（M152）：上游定义面是用户 .py（设置页表单 +
 * {@code exec}），本仓以 builtin 注册表等价承接其**模板公式**——上游随附的三个
 * 模板里 blank 即引擎缺省等权（无需政策面），可移植的两个是：
 *
 * <ul>
 *   <li>{@code vol_target}：波动大的标的少买——权重按近期波动率的倒数分配
 *       （上游 TEMPLATE_VOL_TARGET 同式；{@code np.std} = 总体标准差 ddof=0）；</li>
 *   <li>{@code drawdown}：组合回撤越深整体买入预算越小（反鞅），个股间等权
 *       （上游 TEMPLATE_DRAWDOWN 同式）。</li>
 * </ul>
 *
 * <p>用户自写 Python 政策面登记为实现偏差（checkpoint 补记二百三十二）；本类纯
 * 函数、零引擎依赖，运行期异常由引擎侧统一兜底回等权并计数。
 */
public final class BuiltinPositionPolicies {

    /** 内置策略 id 集（请求面校验用；提示文案同列）。 */
    public static final Set<String> IDS = Set.of("vol_target", "drawdown");

    private BuiltinPositionPolicies() {
    }

    /**
     * 解析策略 id → compute 函数；未知 id 返回 null（请求层 400）。
     * params 缺项取上游模板 default；越界值按模板表单 min/max 钳制。
     */
    public static PositionPolicyContract.ComputeFn resolve(String id,
                                                           Map<String, Object> params) {
        Map<String, Object> p = params == null ? Map.of() : params;
        return switch (id) {
            case "vol_target" -> volTarget(intParam(p, "window", 20, 5, 60));
            case "drawdown" -> drawdown(doubleParam(p, "max_drawdown", 20.0, 5.0, 50.0),
                    doubleParam(p, "floor_scale", 0.3, 0.0, 1.0));
            default -> null;
        };
    }

    /** 波动率目标：inv = 1/max(std(近 window 日收益), 1e-6)，归一化为权重。 */
    private static PositionPolicyContract.ComputeFn volTarget(int window) {
        return ctx -> {
            List<Double> inv = new ArrayList<>(ctx.selected().size());
            for (PositionPolicyContract.Candidate cand : ctx.selected()) {
                List<Double> all = ctx.recentReturns().getOrDefault(cand.symbol(), List.of());
                int from = Math.max(0, all.size() - window);
                List<Double> rets = all.subList(from, all.size());
                // 样本不足 5 个按 2% 波动率兜底（上游 compute 同式）
                double vol = rets.size() >= 5 ? populationStd(rets) : 0.02;
                inv.add(1.0 / Math.max(vol, 1e-6));
            }
            double total = 0.0;
            for (Double v : inv) {
                total += v;
            }
            List<Double> weights = new ArrayList<>(inv.size());
            for (Double v : inv) {
                weights.add(total > 0 ? v / total : Double.NaN);
            }
            return new PositionPolicyContract.PositionSizingResult(weights, 1.0);
        };
    }

    /** 回撤自适应：scale = max(floor, 1 − |回撤|/max(容忍回撤, 1e-6))，个股等权。 */
    private static PositionPolicyContract.ComputeFn drawdown(double maxDrawdownPct,
                                                             double floorScale) {
        return ctx -> {
            double maxDd = maxDrawdownPct / 100.0;
            double drawdown = Math.abs(Math.min(ctx.portfolio().drawdown(), 0.0));
            double scale = Math.max(floorScale, 1.0 - drawdown / Math.max(maxDd, 1e-6));
            int n = ctx.selected().size();
            List<Double> weights = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                weights.add(1.0 / n);
            }
            return new PositionPolicyContract.PositionSizingResult(weights, scale);
        };
    }

    /** 总体标准差（{@code np.std} ddof=0 同式；两遍法避免灾难性抵消）。 */
    private static double populationStd(List<Double> values) {
        double mean = 0.0;
        for (Double v : values) {
            mean += v;
        }
        mean /= values.size();
        double variance = 0.0;
        for (Double v : values) {
            double d = v - mean;
            variance += d * d;
        }
        return Math.sqrt(variance / values.size());
    }

    private static int intParam(Map<String, Object> params, String key, int deft,
                                int min, int max) {
        Object raw = params.get(key);
        if (!(raw instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            return deft;
        }
        return Math.max(min, Math.min(max, number.intValue()));
    }

    private static double doubleParam(Map<String, Object> params, String key, double deft,
                                      double min, double max) {
        Object raw = params.get(key);
        if (!(raw instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            return deft;
        }
        return Math.max(min, Math.min(max, number.doubleValue()));
    }
}
