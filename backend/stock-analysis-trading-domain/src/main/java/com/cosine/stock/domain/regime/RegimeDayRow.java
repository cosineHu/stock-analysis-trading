package com.cosine.stock.domain.regime;

import java.time.LocalDate;

/**
 * 市场环境日级行（上游 regime_history/part.parquet 行 schema 的 Java 形态）：
 * 一天一行，由 enriched 个股面板聚合而来（app 层 RegimeBuilderExe），
 * 4 维子分与离散状态由 {@link RegimeMath} 判定，情绪周期阶段由
 * {@link MarketPhase#classifyPhaseSeries} 全序重标（单日算不出——EMA 平滑 +
 * 持续性确认需要完整日序）。
 *
 * <p>指数涨幅 {@code indexPct} 缺指数日K数据面时诚实退 0（上游
 * _load_index_pct 失败即空 map 同款 fail-open，权重 0.50 的趋势维半失真
 * ——本仓无 instruments/指数历史面，见 checkpoint §十三 诚实边界）。
 *
 * @param date               交易日
 * @param state              五档状态 strong/lean_strong/range/lean_weak/weak
 * @param score              综合情绪分 0-100
 * @param limitUp            涨停家数
 * @param limitDown          跌停家数
 * @param brokenLimit        断板家数（昨涨停今未涨停）
 * @param maxConsecutive     最高连板数
 * @param sealRate           封板率 = limit_up/(limit_up+broken)（无样本 → 0.5）
 * @param upCount            上涨家数
 * @param downCount          下跌家数
 * @param upRatio            涨跌比（down=0 时 = up 或 1.0）
 * @param indexPct           指数日涨幅（小数；无指数面 → 0）
 * @param aboveMa20Pct       MA20 上方占比（0-1）
 * @param totalAmount        全市场成交额
 * @param avgTurnover        平均成交额
 * @param avgPct             均涨幅（小数）
 * @param medianPct          中位涨幅（小数）
 * @param strongUpPct        涨幅 ≥3% 占比（0-100）
 * @param strongDownPct      跌幅 ≤-3% 占比（0-100）
 * @param strongDiffPct      强弱差 = strongUpPct − strongDownPct
 * @param profitScore        赚钱维度分 0-100
 * @param speculationScore   投机维度分 0-100
 * @param resilienceScore    抗跌维度分 0-100
 * @param trendScore         趋势维度分 0-100
 * @param firstBoard         首板家数（连板=1）
 * @param ge2Count           2 板及以上家数
 * @param ge3Count           3 板及以上家数
 * @param ge5Count           5 板及以上家数
 * @param ladderCompleteness 梯队完整度（2..height 档位非空占比；height&lt;3 → 0）
 * @param promoPool          晋级率分母（昨日连板池家数）
 * @param promoRate          晋级率（池 &lt;10 家 → null，小样本噪声不造数）
 * @param phase              情绪周期阶段 ice/ignite/rally/climax/ebb/repair
 *                           （重标前 null）
 */
public record RegimeDayRow(
        LocalDate date,
        String state,
        int score,
        int limitUp,
        int limitDown,
        int brokenLimit,
        int maxConsecutive,
        double sealRate,
        int upCount,
        int downCount,
        double upRatio,
        double indexPct,
        double aboveMa20Pct,
        double totalAmount,
        double avgTurnover,
        double avgPct,
        double medianPct,
        double strongUpPct,
        double strongDownPct,
        double strongDiffPct,
        int profitScore,
        int speculationScore,
        int resilienceScore,
        int trendScore,
        int firstBoard,
        int ge2Count,
        int ge3Count,
        int ge5Count,
        double ladderCompleteness,
        int promoPool,
        Double promoRate,
        String phase) {
}
