package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.factor.FactorInputs;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.WindowFeatures;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 因子排名研究（TSP strategy/builtin/factor_rank_research.py 全量移植；
 * META research_only=true）。
 *
 * <p>语义（<b>截面策略</b>，实现 {@link CrossSectionalStrategy}）：对每个因子取
 * 当日全市场截面 min-max 归一化（截面极差 = 0 → 恒 0.5；directions 声明 "low"
 * 的因子取 1−norm），按权重占比加权求和 × 100 = 截面分；任一因子值缺失
 * （历史不足 → NaN）的标的得分清零（all_finite 门控）。入场 = 得分 ≥
 * entry_score 且按分高到低截断 top_rank（并列保持 symbol 轴序——TSP 资产轴为
 * symbol 升序稳定排序）；出场 = 得分 ≤ exit_score。
 *
 * <p>参数（META 默认 + 本侧显式化的映射参数）：entry_score=70.0（0~100）、
 * exit_score=40.0（0~100，须 ≤ entry_score）、top_rank=20（1~100）、
 * scoring=<b>必填</b>（因子→正权重，≤4 个；TSP 由 params 直传、本侧 schema 声明）、
 * directions=可选（因子→"high"/"low"，键 ⊆ scoring）。
 *
 * <p>因子值解析（两路）：<b>内置列</b>（momentum_5d/10d/20d/30d/60d、change_pct、
 * vol_ratio_5d、vol_ma5、ma5/10/20/30/60、macd_dif/dea、rsi_6/14/24、
 * boll_upper/lower、kdj_k/d/j、atr_14、turnover_rate、amount）走窗口访问器；
 * <b>注册因子</b>（自定义 uf_ / 复合 cf_ / 虚拟）走 {@link RegisteredFactorFeatures}
 * ——把候选窗口反构成面板经 {@code FactorMaterializer} 沿依赖链物化后取各标的
 * 末根值（TSP v0.3.35 {@code matrix.py _registered_matrix_feature} 对偶）。
 * 两路都不认识的因子名 → fail-closed 抛出。
 *
 * <p><b>注册表来源</b>：默认实例用内置注册表（{@code FactorRegistry.withBuiltinDefaults()}）；
 * app 装配传入共享单例（含运行期注册的用户自定义因子），见
 * {@code ScreenerBeansConfig}。两路对同一内置列必须同值（F32 口径）。
 */
public final class FactorRankResearchStrategy implements BuiltinStrategy, CrossSectionalStrategy {

    private static final int MAX_FACTORS = 4;
    private static final Set<String> VALID_DIRECTIONS = Set.of("high", "low");

    /** 注册因子解析面（内置注册表兜底——单测/无 Spring 场景可用）。 */
    private final com.cosine.stock.domain.factor.FactorRegistry factorRegistry;

    /** 无参构造（内置注册表）：既有单测与注册表默认装配路径。 */
    public FactorRankResearchStrategy() {
        this(com.cosine.stock.domain.factor.FactorRegistry.withBuiltinDefaults());
    }

    /**
     * 携带注册表构造：app 装配传共享单例（含运行期注册的用户自定义/复合因子）。
     * 内置注册表实例不含 uf_/cf_，只有走此构造才能解析用户因子。
     */
    public FactorRankResearchStrategy(com.cosine.stock.domain.factor.FactorRegistry factorRegistry) {
        this.factorRegistry = factorRegistry;
    }

    @Override
    public String id() {
        return "factor_rank_research";
    }

    @Override
    public String name() {
        return "因子排名研究";
    }

    @Override
    public String description() {
        return "受控多因子截面评分、阈值与排名选股策略";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.floatParam("entry_score", "入场最低分", 70.0, 0.0, 100.0, 5.0),
                StrategyParam.floatParam("exit_score", "离场最高分", 40.0, 0.0, 100.0, 5.0),
                StrategyParam.intParam("top_rank", "每日最多入选", 20, 1, 100),
                StrategyParam.requiredMap("scoring", "因子权重映射"),
                StrategyParam.optionalMap("directions", "因子方向映射"));
    }

    /** 单标的评估无定义（截面依赖全市场窗口）——显式失败。 */
    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        throw new UnsupportedOperationException(
                "factor_rank_research 是截面策略，请经 evaluateCrossSection 全市场评估");
    }

    @Override
    public List<StrategySignal> evaluateCrossSection(List<StrategyWindow> windows,
                                                     StrategyParams params) {
        double entryScore = params.decimal("entry_score");
        double exitScore = params.decimal("exit_score");
        int topRank = params.integer("top_rank");
        if (exitScore > entryScore) {
            throw new IllegalArgumentException("exit_score must not exceed entry_score");
        }
        Map<String, Double> scoring = validatedScoring(params.map("scoring"));
        Map<String, String> directions = validatedDirections(params.map("directions"), scoring);
        // 注册因子（自定义/复合/虚拟）先在候选窗口集上物化（TSP v0.3.35 回移）
        Set<String> registered = RegisteredFactorFeatures.registeredAmong(
                scoring.keySet(), factorRegistry);
        RegisteredFactorFeatures registeredValues =
                RegisteredFactorFeatures.materialize(windows, registered, factorRegistry);

        int n = windows.size();
        double totalWeight = 0.0;
        for (double w : scoring.values()) {
            totalWeight += w;
        }
        double[] score = new double[n];
        boolean[] allFinite = new boolean[n];
        java.util.Arrays.fill(allFinite, true);

        for (Map.Entry<String, Double> factor : scoring.entrySet()) {
            String name = factor.getKey();
            double weight = factor.getValue();
            double[] values = new double[n];
            boolean[] finite = new boolean[n];
            double rowMin = Double.POSITIVE_INFINITY;
            double rowMax = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                values[i] = feature(windows.get(i), name, registeredValues);
                finite[i] = Double.isFinite(values[i]);
                allFinite[i] &= finite[i];
                if (finite[i]) {
                    rowMin = Math.min(rowMin, values[i]);
                    rowMax = Math.max(rowMax, values[i]);
                }
            }
            double range = rowMax - rowMin;
            boolean varying = Double.isFinite(range) && range > 0;
            double normalizedWeight = weight / totalWeight;
            for (int i = 0; i < n; i++) {
                if (!finite[i]) {
                    continue;
                }
                double normalized = varying ? (values[i] - rowMin) / range : 0.5;
                if ("low".equals(directions.get(name))) {
                    normalized = 1.0 - normalized;
                }
                score[i] += normalized * normalizedWeight;
            }
        }
        for (int i = 0; i < n; i++) {
            score[i] *= 100.0;
            if (!allFinite[i]) {
                score[i] = 0.0;
            }
        }

        // entry：得分达阈 + top_rank 截断（稳定排序，并列保持入参 symbol 轴序）
        List<Integer> eligible = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (score[i] >= entryScore) {
                eligible.add(i);
            }
        }
        if (eligible.size() > topRank) {
            eligible.sort((a, b) -> Double.compare(score[b], score[a]));   // List.sort 稳定
            eligible = new ArrayList<>(eligible.subList(0, topRank));
        }
        java.util.Set<Integer> entered = new java.util.HashSet<>(eligible);

        List<StrategySignal> signals = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            signals.add(StrategySignal.scored(entered.contains(i), score[i] <= exitScore, score[i]));
        }
        return signals;
    }

    private double feature(StrategyWindow w, String name, RegisteredFactorFeatures registered) {
        // 注册因子优先：只有「注册表认识且不是内置面板列」的名字走物化路径。
        // 内置面板列恒走下方窗口访问器（两路同值，但内置路径零物化开销）。
        if (registered != null && registered.has(name)) {
            return registered.value(w.symbol(), name);
        }
        return switch (name) {
            case "momentum_5d" -> WindowFeatures.momentum(w, 5);
            case "momentum_10d" -> WindowFeatures.momentum(w, 10);
            case "momentum_20d" -> WindowFeatures.momentum(w, 20);
            case "momentum_30d" -> WindowFeatures.momentum(w, 30);
            case "momentum_60d" -> WindowFeatures.momentum(w, 60);
            case "change_pct" -> w.changePct(0);
            case "vol_ratio_5d" -> w.volRatio5d(0);
            case "vol_ma5" -> w.bar(0) == null ? Double.NaN : orNan(w.bar(0).volMa5());
            case "ma5" -> w.ma5(0);
            case "ma10" -> w.ma10(0);
            case "ma20" -> w.ma20(0);
            case "ma30" -> w.ma30(0);
            case "ma60" -> w.ma60(0);
            case "macd_dif" -> w.macdDif(0);
            case "macd_dea" -> w.macdDea(0);
            case "rsi_6" -> w.rsi(6, 0);
            case "rsi_14" -> w.rsi(14, 0);
            case "rsi_24" -> w.rsi(24, 0);
            case "boll_upper" -> w.bollUpper(0);
            case "boll_lower" -> w.bollLower(0);
            case "kdj_k" -> w.kdjK(0);
            case "kdj_d" -> w.kdjD(0);
            case "atr_14" -> w.bar(0) == null ? Double.NaN : orNan(w.bar(0).atr14());
            case "turnover_rate" -> w.turnoverRate(0);
            case "amount" -> w.amount(0);
            default -> throw new IllegalArgumentException("unsupported factor: " + name);
        };
    }

    private static double orNan(Double v) {
        return v == null ? Double.NaN : v;
    }

    /** 镜像 _validated_scoring：非空、≤4 因子、名称非空、权重有限正数。 */
    private Map<String, Double> validatedScoring(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("factor-rank research requires a non-empty scoring mapping");
        }
        if (raw.size() > MAX_FACTORS) {
            throw new IllegalArgumentException(
                    "factor-rank research supports at most %d factors".formatted(MAX_FACTORS));
        }
        Map<String, Double> scoring = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String name = e.getKey();
            if (name == null || name.isEmpty()) {
                throw new IllegalArgumentException("scoring factor names must be non-empty strings");
            }
            double weight;
            try {
                weight = ((Number) java.util.Objects.requireNonNull(e.getValue())).doubleValue();
            } catch (ClassCastException | NullPointerException ex) {
                throw new IllegalArgumentException("scoring weight for '" + name + "' must be numeric", ex);
            }
            if (!Double.isFinite(weight) || weight <= 0.0) {
                throw new IllegalArgumentException(
                        "scoring weight for '" + name + "' must be finite and positive");
            }
            scoring.put(name, weight);
        }
        return scoring;
    }

    /** 镜像 _validated_directions：键 ⊆ scoring，值 ∈ {high, low}。 */
    private Map<String, String> validatedDirections(Map<String, Object> raw,
                                                    Map<String, Double> scoring) {
        if (raw == null) {
            return Map.of();
        }
        for (String name : raw.keySet()) {
            if (!scoring.containsKey(name)) {
                throw new IllegalArgumentException(
                        "directions contain factors absent from scoring: " + name);
            }
        }
        Map<String, String> directions = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            Object value = e.getValue();
            if (value == null || !VALID_DIRECTIONS.contains(value.toString())) {
                throw new IllegalArgumentException("direction for '" + e.getKey()
                        + "' must be one of " + VALID_DIRECTIONS);
            }
            directions.put(e.getKey(), value.toString());
        }
        return directions;
    }
}
