package com.cosine.stock.domain.indicator;

import java.util.Map;

/**
 * 市场温度计四维权重（票 M2-05；§10.1）。配置中心键
 * {@code market.temperature.weights}（V9 注册，USER scope，JSON）——
 * JSON → Map 的解析在 app 层，本值对象只做 fail-closed 校验与归一。
 *
 * <p>约定：四维非负有限数、和 &gt; 0（不要求和为 100）；计算时内部归一为份额
 * （和为 1）。子分缺失时其份额剔除重归一（数据缺失不伪装成 0 分，
 * {@link MarketIndicatorsCalculator}）。
 *
 * @param trendBreadth         趋势广度权重（站稳 ma20 占比维度）
 * @param advanceParticipation 上涨参与度权重
 * @param liquidity            流动性权重（成交额相对基线维度）
 * @param speculation          投机活跃度权重（涨停/近涨停维度）
 */
public record TemperatureWeights(
        double trendBreadth,
        double advanceParticipation,
        double liquidity,
        double speculation) {

    public TemperatureWeights {
        boolean finiteNonNegative = Double.isFinite(trendBreadth) && Double.isFinite(advanceParticipation)
                && Double.isFinite(liquidity) && Double.isFinite(speculation)
                && trendBreadth >= 0 && advanceParticipation >= 0
                && liquidity >= 0 && speculation >= 0;
        if (!finiteNonNegative) {
            throw new IllegalArgumentException(
                    "temperature weights must be finite non-negative numbers");
        }
        if (trendBreadth + advanceParticipation + liquidity + speculation <= 0) {
            throw new IllegalArgumentException("temperature weights must sum > 0");
        }
    }

    /** 均衡默认（注册表 default_value 同值：各 25）。 */
    public static TemperatureWeights balanced() {
        return new TemperatureWeights(25, 25, 25, 25);
    }

    /**
     * 注册表 JSON 反序列化产物 → 权重（fail-closed：四键齐全且为有限数，否则 IAE）。
     */
    public static TemperatureWeights fromMap(Map<String, ?> map) {
        if (map == null) {
            throw new IllegalArgumentException("temperature weights map is required");
        }
        return new TemperatureWeights(
                requireWeight(map, "trendBreadth"),
                requireWeight(map, "advanceParticipation"),
                requireWeight(map, "liquidity"),
                requireWeight(map, "speculation"));
    }

    private static double requireWeight(Map<String, ?> map, String key) {
        Object raw = map.get(key);
        if (!(raw instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw new IllegalArgumentException(
                    "temperature weight '" + key + "' must be a finite number, got: " + raw);
        }
        return n.doubleValue();
    }

    private double total() {
        return trendBreadth + advanceParticipation + liquidity + speculation;
    }

    /** 趋势广度份额（四份额和为 1）。 */
    public double trendBreadthShare() {
        return trendBreadth / total();
    }

    /** 上涨参与度份额。 */
    public double advanceParticipationShare() {
        return advanceParticipation / total();
    }

    /** 流动性份额。 */
    public double liquidityShare() {
        return liquidity / total();
    }

    /** 投机活跃度份额。 */
    public double speculationShare() {
        return speculation / total();
    }
}
