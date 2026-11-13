package com.cosine.stock.domain.regime;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 市场环境评分引擎（上游 services/regime_builder.py 纯函数段直移）：
 * 4 个轻量维度（赚钱/投机/抗跌/趋势）加权综合分 + 五档离散状态。
 *
 * <p>维度取舍（上游设计记录）：不复制看板的「量能/主线」维度——它们依赖
 * vol_ratio_5d/概念主线等重列，全量回填补算会爆内存，且对历史择时影响小。
 * 各子维 low/high 用 A 股 2022-2026 真实 p15/p85 分位数校准，使综合分呈健康
 * 钟形（避免两极化/挤压震荡）。
 *
 * <p>{@link #score} 对非有限输入取中性 50（「该维度不可计算」，既不伪造看多
 * 也不伪造看空——上游 2026-09-15 停牌补零 avg_pct=inf 中断整段计算的修复口径）。
 */
public final class RegimeMath {

    /** 维度权重：赚钱 0.35 / 投机 0.25 / 抗跌 0.20 / 趋势 0.20。 */
    public static final double WEIGHT_PROFIT = 0.35;
    public static final double WEIGHT_SPECULATION = 0.25;
    public static final double WEIGHT_RESILIENCE = 0.20;
    public static final double WEIGHT_TREND = 0.20;

    /** 五档离散阈值（与看板情绪分统一）。 */
    public static final int STATE_STRONG = 70;
    public static final int STATE_LEAN_STRONG = 55;
    public static final int STATE_RANGE = 45;
    public static final int STATE_LEAN_WEAK = 30;

    /** 状态 → 展示名（上游 STATE_LABELS）。 */
    public static final Map<String, String> STATE_LABELS = Map.of(
            "strong", "强势",
            "lean_strong", "偏强",
            "range", "震荡",
            "lean_weak", "偏弱",
            "weak", "弱势");

    private RegimeMath() {
    }

    /**
     * 线性归一：value 在 [low, high] 映射到 [0, 100]，钳制边界；high ≤ low → 50；
     * 非有限输入 → 中性 50（上游同款）。
     */
    public static double score(double value, double low, double high) {
        if (high <= low) {
            return 50.0;
        }
        if (!Double.isFinite(value)) {
            return 50.0;
        }
        return Math.max(0, Math.min(100, Math.round((value - low) / (high - low) * 100)));
    }

    /** 聚合后的日级环境指标（评分输入，上游 metrics dict 的字段面）。 */
    public record DailyMetrics(
            double upPct,
            double avgPct,
            double medianPct,
            double strongUpPct,
            double strongDownPct,
            int limitUp,
            double sealRate,
            int maxConsecutive,
            double indexPct,
            double aboveMa20Pct) {

        /** 强弱差 = 强势股占比 − 大跌股占比。 */
        public double strongDiffPct() {
            return strongUpPct - strongDownPct;
        }
    }

    /** 4 维子分 + 综合分（0-100，未取整综合分由 classifyState 取整离散化）。 */
    public record SubScores(double profit, double speculation, double resilience,
                            double trend, double score) {
    }

    /**
     * 4 维子分 + 加权综合分。
     *
     * <ul>
     *   <li><b>赚钱</b>：涨家数占比(p15/p85=21/75)×0.45 + 均涨幅(-1.2/1.3)×0.25
     *       + 中位涨幅×0.20 + 强弱差(-13/14)×0.10；</li>
     *   <li><b>投机</b>：涨停数(35/97)×0.30 + 封板率(57/75)×0.40 + 连板高度(4/9)×0.30；</li>
     *   <li><b>抗跌</b>：100 − 大跌股占比(2/18)（只用 strong_down_pct——down_pct 与
     *       up_pct 是同一信息的正反面，叠加会放大两极化；大跌日子分趋 0）；</li>
     *   <li><b>趋势</b>：指数涨幅(-2.5/2.5 对称)×0.50 + MA20 上方占比(22/76)×0.50。</li>
     * </ul>
     */
    public static SubScores computeSubScores(DailyMetrics m) {
        double profit =
                score(m.upPct(), 21, 75) * 0.45
                        + score(m.avgPct() * 100, -1.2, 1.3) * 0.25
                        + score(m.medianPct() * 100, -1.2, 1.3) * 0.20
                        + score(m.strongDiffPct(), -13, 14) * 0.10;
        double speculation =
                score(m.limitUp(), 35, 97) * 0.30
                        + score((m.sealRate() <= 0 ? 0.5 : m.sealRate()) * 100, 57, 75) * 0.40
                        + score(m.maxConsecutive(), 4, 9) * 0.30;
        double resilience = 100 - score(m.strongDownPct(), 2, 18);
        double trend =
                score(m.indexPct() * 100, -2.5, 2.5) * 0.50
                        + score((m.aboveMa20Pct() <= 0 ? 0.5 : m.aboveMa20Pct()) * 100, 22, 76) * 0.50;
        double composite = Math.max(0, Math.min(100,
                profit * WEIGHT_PROFIT + speculation * WEIGHT_SPECULATION
                        + resilience * WEIGHT_RESILIENCE + trend * WEIGHT_TREND));
        return new SubScores(profit, speculation, resilience, trend, composite);
    }

    /** 离散状态 + 综合分（取整）。 */
    public record StateScore(String state, int score) {
    }

    /** 规则引擎：≥70 强势 / ≥55 偏强 / ≥45 震荡 / ≥30 偏弱 / 其余弱势。 */
    public static StateScore classifyState(DailyMetrics m) {
        SubScores sub = computeSubScores(m);
        int score = (int) Math.max(0, Math.min(100, Math.round(sub.score())));
        String state;
        if (score >= STATE_STRONG) {
            state = "strong";
        } else if (score >= STATE_LEAN_STRONG) {
            state = "lean_strong";
        } else if (score >= STATE_RANGE) {
            state = "range";
        } else if (score >= STATE_LEAN_WEAK) {
            state = "lean_weak";
        } else {
            state = "weak";
        }
        return new StateScore(state, score);
    }

    /** 状态展示名（未知 id 原样返回）。 */
    public static String stateLabel(String state) {
        return STATE_LABELS.getOrDefault(state, state);
    }

    /** 状态分布行（/states 端点投影面）。 */
    public static Map<String, Object> distributionRow(String state, long count, long total) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("state", state);
        row.put("label", stateLabel(state));
        row.put("count", count);
        row.put("pct", total > 0 ? Math.round(count / (double) total * 1000.0) / 10.0 : 0.0);
        return row;
    }
}
