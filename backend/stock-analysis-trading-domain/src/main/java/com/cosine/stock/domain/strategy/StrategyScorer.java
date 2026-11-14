package com.cosine.stock.domain.strategy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 截面评分器（checkpoint §二十九，M2 A1 scoring 求值面收口）：TSP
 * {@code backtest/matrix.py build_matrix_score} 运行面（as-of 单日截面）语义的
 * Java 对偶——{@code score = 100 × Σᵢ[归一ᵢ × (wᵢ/Σw)]}。
 *
 * <p><b>逐条对拍上游</b>（变量名对齐源码）：
 * <ul>
 *   <li>0 权重条目不参与（上游 {@code weights = {k: w for ... if w != 0}}）；
 *       有效权重为空或 Σw ≤ 0 → 全零分（上游走 order_by/fallback 兜底分支，
 *       本仓运行面对应「不接线评分、保留策略自带分」，调用方同语义守护）</li>
 *   <li>行 min/max 为<b>候选集截面</b>（universe = 命中集），只统计有限值
 *       （上游 {@code np.min(..., where=finite & universe, initial=±inf)}）</li>
 *   <li>归一：{@code (v−row_min)/row_range}；截面不变化
 *       （{@code range ≤ 0} 或非有限）→ 0.5（上游 varying_rows 兜底）</li>
 *   <li>{@code directions=low} → {@code 1−归一}（仅有限值位翻转）</li>
 *   <li><b>fail-closed 零分</b>：任一评分字段非有限（缺列/null/NaN/±Inf）
 *       → 该行 score = 0（上游 {@code score[~all_finite] = 0}）——null 不补零，
 *       也不臆造缺档因子值</li>
 * </ul>
 *
 * <p>排序契约在调用方：上游按 score 降序（{@code descending=True}，Python 稳定
 * 排序 → 并列保持 symbol 升序），Java 侧 {@code List#sort} 同为稳定排序。
 */
public final class StrategyScorer {

    private StrategyScorer() {
    }

    /**
     * 候选行截面评分。{@code rows} 即 universe（命中集，含待判 fail-closed 行）；
     * 返回与 rows 等长的分数数组（顺序对应），调用方逐行回填 {@code "score"} 键。
     */
    public static double[] scoreRows(List<Map<String, Object>> rows,
                                     Map<String, Double> scoring,
                                     Map<String, String> directions) {
        double[] scores = new double[rows.size()];
        Map<String, Double> weights = new LinkedHashMap<>();
        double totalWeight = 0;
        for (Map.Entry<String, Double> e : scoring.entrySet()) {
            double w = e.getValue() == null ? 0 : e.getValue();
            if (w != 0) {
                weights.put(e.getKey(), w);
                totalWeight += w;
            }
        }
        if (weights.isEmpty() || totalWeight <= 0) {
            return scores;
        }
        int n = rows.size();
        boolean[] allFinite = new boolean[n];
        java.util.Arrays.fill(allFinite, true);
        for (Map.Entry<String, Double> field : weights.entrySet()) {
            String name = field.getKey();
            double weight = field.getValue() / totalWeight;
            double[] values = new double[n];
            boolean[] finite = new boolean[n];
            double rowMin = Double.POSITIVE_INFINITY;
            double rowMax = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                Object raw = rows.get(i).get(name);
                values[i] = raw instanceof Number num ? num.doubleValue() : Double.NaN;
                finite[i] = Double.isFinite(values[i]);
                if (finite[i]) {
                    rowMin = Math.min(rowMin, values[i]);
                    rowMax = Math.max(rowMax, values[i]);
                }
                allFinite[i] &= finite[i];
            }
            double rowRange = rowMax - rowMin;
            boolean varying = Double.isFinite(rowRange) && rowRange > 0;
            boolean low = "low".equals(directions == null ? null : directions.get(name));
            for (int i = 0; i < n; i++) {
                if (!finite[i]) {
                    continue;   // 非有限位贡献 0（上游 scratch 保持初值）
                }
                double norm = varying ? (values[i] - rowMin) / rowRange : 0.5;
                if (low) {
                    norm = 1 - norm;
                }
                scores[i] += norm * weight;
            }
        }
        for (int i = 0; i < n; i++) {
            scores[i] *= 100;
            if (!allFinite[i]) {
                scores[i] = 0;
            }
        }
        return scores;
    }

    // ------------------------------------------------- effective scoring（上游 app/strategy/scoring.py 对偶）

    /**
     * 有效评分解析（上游 {@code effective_scoring} 1:1）：
     * {@code scoring_replace=true} → 覆盖档整体替换（非映射 → 空表）；
     * 否则默认（META 种子）+ 覆盖档局部合并。非数值权重键跳过
     * （上游 {@code float(weight)} 抛错炸整个策略运行——本侧降级为该键不参与，
     * 配置垃圾不毒化运行面，诚实偏差见 checkpoint §二十九）。
     */
    public static Map<String, Double> effectiveScoring(Map<String, Double> defaults,
                                                       Map<String, Object> overrides) {
        Object overrideValues = overrides == null ? null : overrides.get("scoring");
        if (overrides != null && Boolean.TRUE.equals(overrides.get("scoring_replace"))) {
            return numericWeights(overrideValues instanceof Map<?, ?> m ? m : Map.of());
        }
        Map<String, Double> merged = new LinkedHashMap<>(defaults == null ? Map.of() : defaults);
        if (overrideValues instanceof Map<?, ?> m) {
            merged.putAll(numericWeights(m));
        }
        return merged;
    }

    /**
     * 评分方向解析（上游 {@code effective_scoring_directions} 1:1）：仅接受
     * {@code high}/{@code low}，其余值丢弃（种子不携带方向，方向仅来自用户覆盖档）。
     */
    public static Map<String, String> scoringDirections(Map<String, Object> overrides) {
        Object raw = overrides == null ? null : overrides.get("scoring_directions");
        if (!(raw instanceof Map<?, ?> m)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            if (e.getKey() == null) {
                continue;
            }
            String direction = String.valueOf(e.getValue());
            if (direction.equals("high") || direction.equals("low")) {
                out.put(String.valueOf(e.getKey()), direction);
            }
        }
        return out;
    }

    private static Map<String, Double> numericWeights(Map<?, ?> raw) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() != null && e.getValue() instanceof Number num) {
                out.put(String.valueOf(e.getKey()), num.doubleValue());
            }
        }
        return out;
    }

    // ------------------------------------------------- 受控虚拟评分因子

    /**
     * 受控虚拟评分域取值（上游 {@code app/factors/registry.py} 受控虚拟域中
     * 本仓运行面承接的三例，窗口滚动式——行只带当日 bar 列，历史域须整窗重算）。
     * 未知域 / 样本不足（滚动窗 min_samples fail-closed）/ 中间值非有限 → null
     * （评分器按非有限处理 → 该行零分；不臆造缺档值）。
     */
    public static Double virtualValue(String field, StrategyWindow window) {
        return switch (field) {
            case "up_days_20d" -> upDays(window, 20);
            case "limit_up_count_60d" -> limitUpCount(window, 60);
            case "turnover_ratio_5d" -> turnoverRatio5d(window);
            default -> null;
        };
    }

    /**
     * 评分域统一取值（回测面板截面评分用；选股路径行自带列值不走此入口）：
     * 受控虚拟域 → {@link #virtualValue}；bar 列域 → 当日 bar getter
     * （衍生族 momentum/amplitude 在 derived 组件，未产出 → null）。未知域 →
     * null（fail-closed 零分，与上游缺列全零同语义；不臆造）。
     */
    public static Double scoringValue(String field, StrategyWindow window) {
        Double virtual = virtualValue(field, window);
        if (virtual != null) {
            return virtual;
        }
        return switch (field) {
            case "open" -> box(window.open(0));
            case "high" -> box(window.high(0));
            case "low" -> box(window.low(0));
            case "close" -> box(window.close(0));
            case "volume" -> box(window.volume(0));
            case "amount" -> box(window.amount(0));
            case "turnover_rate" -> box(window.turnoverRate(0));
            case "consecutive_limit_ups" ->
                    window.consecutiveLimitUps(0) < 0 ? null : (double) window.consecutiveLimitUps(0);
            case "consecutive_limit_downs" -> box(window.bar(0) == null ? null
                    : (double) window.bar(0).consecutiveLimitDowns());
            case "change_pct" -> box(window.changePct(0));
            case "vol_ratio_5d" -> box(window.volRatio5d(0));
            case "prev_close" -> box(window.bar(0) == null ? null : window.bar(0).prevClose());
            case "ma5" -> box(window.ma5(0));
            case "ma10" -> box(window.ma10(0));
            case "ma20" -> box(window.ma20(0));
            case "ma30" -> box(window.ma30(0));
            case "ma60" -> box(window.ma60(0));
            case "macd_dif" -> box(window.macdDif(0));
            case "macd_dea" -> box(window.macdDea(0));
            case "rsi_6" -> box(window.rsi(6, 0));
            case "rsi_14" -> box(window.rsi(14, 0));
            case "rsi_24" -> box(window.rsi(24, 0));
            case "boll_upper" -> box(window.bollUpper(0));
            case "boll_lower" -> box(window.bollLower(0));
            case "kdj_k" -> box(window.kdjK(0));
            case "kdj_d" -> box(window.kdjD(0));
            case "momentum_5d", "momentum_10d", "momentum_20d", "momentum_30d",
                 "momentum_60d", "amplitude", "annual_vol_20d" -> {
                StrategyBar bar = window.bar(0);
                yield bar == null || bar.derived() == null ? null
                        : box(switch (field) {
                            case "momentum_5d" -> bar.derived().momentum5d();
                            case "momentum_10d" -> bar.derived().momentum10d();
                            case "momentum_20d" -> bar.derived().momentum20d();
                            case "momentum_30d" -> bar.derived().momentum30d();
                            case "momentum_60d" -> bar.derived().momentum60d();
                            case "amplitude" -> bar.derived().amplitude();
                            default -> bar.derived().annualVol20d();
                        });
            }
            default -> null;
        };
    }

    private static Double box(Double v) {
        return v == null || Double.isNaN(v) ? null : v;
    }

    /**
     * 近 N 有效日上涨天数（上游 {@code (change>0).rolling_sum(N, min_samples=N)}）：
     * 需 N+1 根 bar（N 个日间变动），任一 close 非有限 → null。
     */
    private static Double upDays(StrategyWindow window, int days) {
        if (window.size() < days + 1) {
            return null;
        }
        int count = 0;
        for (int barsAgo = 0; barsAgo < days; barsAgo++) {
            double close = window.close(barsAgo);
            double prev = window.close(barsAgo + 1);
            // prev == 0 → 上游 _ratio 守卫得 None → 整窗样本不足 fail-closed null
            if (!Double.isFinite(close) || !Double.isFinite(prev) || prev == 0) {
                return null;
            }
            if (close > prev) {
                count++;
            }
        }
        return (double) count;
    }

    /**
     * 近 N 有效日涨停天数（上游 {@code (consecutive_limit_ups>0).rolling_sum(N)}，
     * fill_null(0) → 非涨停日计 0）：需 N 根 bar。
     */
    private static Double limitUpCount(StrategyWindow window, int days) {
        if (window.size() < days) {
            return null;
        }
        int count = 0;
        for (int barsAgo = 0; barsAgo < days; barsAgo++) {
            if (window.consecutiveLimitUps(barsAgo) > 0) {
                count++;
            }
        }
        return (double) count;
    }

    /**
     * 换手率 5 日相对强度（上游 {@code turnover_rate / shift(1).rolling_mean(5) − 1}，
     * 分母空/零 → null 的 fail-closed 比值）：需 6 根 bar（今日 + 前 5 有效日，
     * 前置窗不含今日）。
     */
    private static Double turnoverRatio5d(StrategyWindow window) {
        if (window.size() < 6) {
            return null;
        }
        double today = window.turnoverRate(0);
        double base = 0;
        for (int barsAgo = 1; barsAgo <= 5; barsAgo++) {
            double v = window.turnoverRate(barsAgo);
            if (!Double.isFinite(v)) {
                return null;
            }
            base += v;
        }
        base /= 5;
        if (!Double.isFinite(today) || base == 0) {
            return null;
        }
        return today / base - 1;
    }
}
