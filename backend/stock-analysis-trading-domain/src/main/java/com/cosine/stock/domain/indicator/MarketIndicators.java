package com.cosine.stock.domain.indicator;

/**
 * 市场级派生指标日快照（票 M2-05；INTEGRATION-PLAN §10.1 四件，纯 domain 无 Spring）。
 *
 * <p>本组指标为<b>本项目原创口径</b>（TSP 无市场聚合层，非移植、无 golden 对拍、
 * 无 port-trace 义务），公式详见 {@link MarketIndicatorsCalculator} javadoc，
 * 边界由 MarketIndicatorsCalculatorTest 锁定。四件 = 宽度 / 集中度 / 温度计 / 活跃指数。
 *
 * @param breadth          市场宽度族（站稳关键均线的家数/占比 + 上涨参与度计数）
 * @param concentration    市场集中度族（涨幅/成交额头部 10 家占比，0-1）
 * @param temperature      市场温度计（0-100 复合分，四维子分 + 权重加权，权重经
 *                         config_definitions 用户级可调，{@link TemperatureWeights}）
 * @param activeMarketIndex 活跃市值指数（MVP：成交额加权口径，跨日续算；首日基点 1000）
 */
public record MarketIndicators(
        Breadth breadth,
        Concentration concentration,
        Temperature temperature,
        Double activeMarketIndex) {

    public MarketIndicators {
        if (breadth == null || concentration == null || temperature == null) {
            throw new IllegalArgumentException("breadth/concentration/temperature are required");
        }
    }

    /** 空市场哨兵：total=0、全部比率/分数为 null（优雅返回；调用方据 total==0 跳过落盘）。 */
    public static MarketIndicators empty() {
        return new MarketIndicators(
                new Breadth(0, 0, 0, 0, null, null, null, 0, 0),
                new Concentration(null, null),
                new Temperature(null, null, null, null, null),
                null);
    }

    /**
     * 市场宽度：aboveXxxRatio = 站稳该均线家数 / total（total = 当日快照标的数；
     * 历史不足出不了 maN 的标的计入分母、不计入分子——保守口径，比率仅空市场为 null）。
     * advancing/changeKnown = 上涨家数 / 有前收家数（上涨参与度的分子分母）。
     */
    public record Breadth(
            int total,
            int aboveMa5Count,
            int aboveMa20Count,
            int aboveMa60Count,
            Double aboveMa5Ratio,
            Double aboveMa20Ratio,
            Double aboveMa60Ratio,
            int advancingCount,
            int changeKnownCount) {
    }

    /** 市场集中度：头部 10 家占比（0-1）；无上涨家/无成交额时 null；≤10 家恒 1.0（公式性质）。 */
    public record Concentration(Double top10PctGainShare, Double top10AmountShare) {
    }

    /**
     * 市场温度计：四维子分（0-100，null = 数据缺失）+ 复合分 score
     * （可用子分按权重份额加权、份额重归一、[0,100] 封界；四子分全缺 → null）。
     */
    public record Temperature(
            Double trendBreadthScore,
            Double advanceParticipationScore,
            Double liquidityScore,
            Double speculationScore,
            Double score) {
    }
}
