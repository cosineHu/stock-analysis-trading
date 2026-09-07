package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

/**
 * 票 M2-05：市场级派生指标计算（§10.1 四件）——公式性质与边界锁定。
 * 口径为本项目原创（非 TSP 移植，无 golden 对拍），公式详见
 * {@link MarketIndicatorsCalculator} javadoc；本测试断言：
 * 空市场优雅返回 / 单标的 / 极端集中 / 权重归一与缺失重归一 / 活跃指数跨日续算。
 */
class MarketIndicatorsCalculatorTest {

    static final LocalDate D = LocalDate.of(2026, 6, 30);

    static final TemperatureWeights BALANCED = TemperatureWeights.balanced();

    /** enriched 行组装（raw=adjusted 直通；streak 显式给）。 */
    static EnrichedRow row(String symbol, LocalDate date, double prevClose, double close,
                           Double amount, int limitUps) {
        KlineRow k = new KlineRow(symbol, date, prevClose,
                Math.max(prevClose, close) * 1.01, Math.min(prevClose, close) * 0.99,
                close, 1000.0, amount);
        return EnrichedRow.builder(k, k).streaks(new LimitStreak(limitUps, 0)).build();
    }

    /** 平价历史：days 根 close=price（终止于 endInclusive，不含当日）。 */
    static List<EnrichedRow> flatHistory(String symbol, LocalDate endInclusive, int days,
                                         double price, double amount) {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = days; i >= 1; i--) {
            rows.add(row(symbol, endInclusive.minusDays(i), price, price, amount, 0));
        }
        return rows;
    }

    @Test
    void emptyMarketReturnsGracefullyWithZeroCountsAndNullMetrics() {
        MarketIndicators m = MarketIndicatorsCalculator.compute(
                List.of(), List.of(), null, BALANCED);

        assertThat(m.breadth().total()).isZero();
        assertThat(m.breadth().aboveMa5Count()).isZero();
        assertThat(m.breadth().aboveMa20Count()).isZero();
        assertThat(m.breadth().aboveMa60Count()).isZero();
        assertThat(m.breadth().aboveMa5Ratio()).isNull();
        assertThat(m.breadth().advancingCount()).isZero();
        assertThat(m.breadth().changeKnownCount()).isZero();
        assertThat(m.concentration().top10PctGainShare()).isNull();
        assertThat(m.concentration().top10AmountShare()).isNull();
        assertThat(m.temperature().trendBreadthScore()).isNull();
        assertThat(m.temperature().advanceParticipationScore()).isNull();
        assertThat(m.temperature().liquidityScore()).isNull();
        assertThat(m.temperature().speculationScore()).isNull();
        assertThat(m.temperature().score()).isNull();
        assertThat(m.activeMarketIndex()).isNull();
    }

    @Test
    void singleSymbolBreadthConcentrationTemperatureAndIndexSeed() {
        List<EnrichedRow> today = List.of(row("600519.SH", D, 10.0, 11.0, 100.0, 1));
        MarketIndicators m = MarketIndicatorsCalculator.compute(
                today, flatHistory("600519.SH", D.minusDays(1), 60, 10.0, 100.0), null, BALANCED);

        // 宽度：61 行窗口出 ma5/20/60，+10% 站上全部均线
        assertThat(m.breadth().total()).isEqualTo(1);
        assertThat(m.breadth().aboveMa5Count()).isEqualTo(1);
        assertThat(m.breadth().aboveMa20Count()).isEqualTo(1);
        assertThat(m.breadth().aboveMa60Count()).isEqualTo(1);
        assertThat(m.breadth().aboveMa5Ratio()).isEqualTo(1.0);
        assertThat(m.breadth().advancingCount()).isEqualTo(1);
        assertThat(m.breadth().changeKnownCount()).isEqualTo(1);

        // 集中度：单标的族恒 1.0（≤10 家公式性质）
        assertThat(m.concentration().top10PctGainShare()).isEqualTo(1.0);
        assertThat(m.concentration().top10AmountShare()).isEqualTo(1.0);

        // 温度：趋势 100 + 参与 100 + 流动性(1.0→50) + 投机(1 家涨停→5)，均值 63.75
        assertThat(m.temperature().trendBreadthScore()).isEqualTo(100.0);
        assertThat(m.temperature().advanceParticipationScore()).isEqualTo(100.0);
        assertThat(m.temperature().liquidityScore()).isEqualTo(50.0);
        assertThat(m.temperature().speculationScore()).isEqualTo(5.0);
        assertThat(m.temperature().score()).isCloseTo(63.75, within(1e-9));

        // 活跃指数：无前值 → 基点 1000，amount 加权毛收益 1.10 → 1100
        assertThat(m.activeMarketIndex()).isCloseTo(1100.0, within(1e-9));
    }

    @Test
    void extremeConcentrationTop10Shares() {
        // 20 家上涨：1 家 +10%（额 1000）+ 19 家 +1%（额 1）——头部 10 家真实截取
        List<EnrichedRow> today = new ArrayList<>();
        List<EnrichedRow> history = new ArrayList<>();
        today.add(row("600519.SH", D, 10.0, 11.0, 1000.0, 1));
        history.addAll(flatHistory("600519.SH", D.minusDays(1), 20, 10.0, 1000.0));
        for (int i = 1; i <= 19; i++) {
            String symbol = "6000%02d.SH".formatted(i);
            today.add(row(symbol, D, 10.0, 10.1, 1.0, 0));
            history.addAll(flatHistory(symbol, D.minusDays(1), 20, 10.0, 1.0));
        }

        MarketIndicators m = MarketIndicatorsCalculator.compute(today, history, null, BALANCED);

        // 涨幅：top10 = 0.10 + 9×0.01 = 0.19，全量 = 0.29 → 0.6552
        assertThat(m.concentration().top10PctGainShare())
                .isCloseTo(0.19 / 0.29, within(1e-9));
        // 成交额：top10 = 1000 + 9 = 1009，全量 = 1019 → 0.9902
        assertThat(m.concentration().top10AmountShare())
                .isCloseTo(1009.0 / 1019.0, within(1e-9));
        assertThat(m.breadth().advancingCount()).isEqualTo(20);
        assertThat(m.breadth().changeKnownCount()).isEqualTo(20);
    }

    @Test
    void breadthCountsDeclinersAndIndexReflectsDownsideDrag() {
        List<EnrichedRow> today = List.of(
                row("600519.SH", D, 10.0, 11.0, 100.0, 0),   // +10% 站上均线
                row("000001.SZ", D, 10.0, 5.0, 100.0, 0));   // -50% 全部均线下方
        List<EnrichedRow> history = new ArrayList<>();
        history.addAll(flatHistory("600519.SH", D.minusDays(1), 60, 10.0, 100.0));
        history.addAll(flatHistory("000001.SZ", D.minusDays(1), 60, 10.0, 100.0));

        MarketIndicators m = MarketIndicatorsCalculator.compute(today, history, null, BALANCED);

        assertThat(m.breadth().aboveMa5Count()).isEqualTo(1);
        assertThat(m.breadth().aboveMa20Ratio()).isEqualTo(0.5);
        assertThat(m.breadth().advancingCount()).isEqualTo(1);
        assertThat(m.breadth().changeKnownCount()).isEqualTo(2);
        // 温度：趋势 50 + 参与 50 + 流动性 50 + 投机 0 → 37.5
        assertThat(m.temperature().score()).isCloseTo(37.5, within(1e-9));
        // 活跃指数：等额 (1.10 与 0.50) 加权 → 1000 × 0.8
        assertThat(m.activeMarketIndex()).isCloseTo(800.0, within(1e-9));
    }

    @Test
    void shortHistoryMaNullMeansNotAboveButStillInDenominator() {
        List<EnrichedRow> today = List.of(row("600519.SH", D, 10.0, 10.5, 100.0, 0));
        MarketIndicators m = MarketIndicatorsCalculator.compute(
                today, flatHistory("600519.SH", D.minusDays(1), 3, 10.0, 100.0), null, BALANCED);

        assertThat(m.breadth().aboveMa5Count()).isZero();
        assertThat(m.breadth().aboveMa20Ratio()).isZero();   // 分母 total=1：比率 0 非 null
        assertThat(m.temperature().trendBreadthScore()).isZero();
        assertThat(m.temperature().advanceParticipationScore()).isEqualTo(100.0);
        assertThat(m.temperature().liquidityScore()).isEqualTo(50.0);   // 基线=3 日均额 100
        assertThat(m.temperature().score()).isCloseTo(37.5, within(1e-9));
    }

    @Test
    void missingSubScoresRenormalizeWeightsInsteadOfCountingAsZero() {
        // 无回看历史：参与度（无前收）与流动性（无基线）子分缺 → 其权重剔除后重归一
        List<EnrichedRow> today = List.of(
                row("600519.SH", D, 10.0, 11.0, 100.0, 1),
                row("000001.SZ", D, 10.0, 11.0, 100.0, 1));
        MarketIndicators m = MarketIndicatorsCalculator.compute(today, List.of(), null, BALANCED);

        assertThat(m.temperature().advanceParticipationScore()).isNull();
        assertThat(m.temperature().liquidityScore()).isNull();
        assertThat(m.temperature().trendBreadthScore()).isZero();   // total>0 → 比率 0 非 null
        // 可用子分 = 趋势(0) + 投机(2 家涨停→10)，权重各 0.25/0.5 → 5.0
        assertThat(m.temperature().score()).isCloseTo(5.0, within(1e-9));
        // 活跃指数无前收贡献者 → 基线原样
        assertThat(m.activeMarketIndex()).isEqualTo(1000.0);
    }

    @Test
    void extremeWeightsIsolateSubScores() {
        List<EnrichedRow> today = List.of(row("600519.SH", D, 10.0, 10.5, 100.0, 0));
        List<EnrichedRow> history = flatHistory("600519.SH", D.minusDays(1), 3, 10.0, 100.0);

        // 该场景：趋势 0 / 参与 100 / 流动性 50 / 投机 0
        assertThat(MarketIndicatorsCalculator.compute(today, history, null,
                new TemperatureWeights(100, 0, 0, 0)).temperature().score()).isZero();
        assertThat(MarketIndicatorsCalculator.compute(today, history, null,
                new TemperatureWeights(0, 100, 0, 0)).temperature().score()).isEqualTo(100.0);
        assertThat(MarketIndicatorsCalculator.compute(today, history, null,
                new TemperatureWeights(0, 0, 100, 0)).temperature().score()).isEqualTo(50.0);
        // 非和 100 权重（2,1,1,0）：内部归一后与 balanced（投机的 0 分不贡献）同值 37.5
        assertThat(MarketIndicatorsCalculator.compute(today, history, null,
                new TemperatureWeights(2, 1, 1, 0)).temperature().score()).isCloseTo(37.5, within(1e-9));
    }

    @Test
    void liquidityScoreUsesTrailingAverageAndCapsAt100() {
        List<EnrichedRow> history = flatHistory("600519.SH", D.minusDays(1), 25, 10.0, 100.0);

        // 今日额 400 / 基线 100 = 4 → 封顶 2 → 满分 100（权重 (0,0,100,0) 使温度≡流动性子分）
        MarketIndicators capped = MarketIndicatorsCalculator.compute(
                List.of(row("600519.SH", D, 10.0, 10.0, 400.0, 0)), history, null,
                new TemperatureWeights(0, 0, 100, 0));
        assertThat(capped.temperature().liquidityScore()).isEqualTo(100.0);
        assertThat(capped.temperature().score()).isEqualTo(100.0);

        // 今日额 40 / 基线 100 = 0.4 → 20 分
        MarketIndicators low = MarketIndicatorsCalculator.compute(
                List.of(row("600519.SH", D, 10.0, 10.0, 40.0, 0)), history, null,
                new TemperatureWeights(0, 0, 100, 0));
        assertThat(low.temperature().score()).isEqualTo(20.0);

        // 基线只取最近 20 个有额交易日（25 日历史中前 5 日不进均值）
        List<EnrichedRow> longHistory = flatHistory("600519.SH", D.minusDays(1), 25, 10.0, 100.0);
        MarketIndicators windowed = MarketIndicatorsCalculator.compute(
                List.of(row("600519.SH", D, 10.0, 10.0, 100.0, 0)), longHistory, null,
                new TemperatureWeights(0, 0, 100, 0));
        assertThat(windowed.temperature().score()).isEqualTo(50.0);
    }

    @Test
    void activeIndexChainsOvernightWithAmountWeights() {
        List<EnrichedRow> today = List.of(
                row("600519.SH", D, 10.0, 11.0, 1300.0, 1),    // +10%
                row("000001.SZ", D, 10.0, 10.5, 1100.0, 0));   // +5%
        List<EnrichedRow> history = new ArrayList<>();
        history.addAll(flatHistory("600519.SH", D.minusDays(1), 20, 10.0, 1300.0));
        history.addAll(flatHistory("000001.SZ", D.minusDays(1), 20, 10.0, 1100.0));

        // 加权毛收益 = (1300×1.10 + 1100×1.05) / 2400 = 1.077083…
        MarketIndicators chained = MarketIndicatorsCalculator.compute(today, history, 2000.0, BALANCED);
        assertThat(chained.activeMarketIndex()).isCloseTo(2000.0 * 2585.0 / 2400.0, within(1e-9));

        // 无前值 → 1000 基点；非正视同缺失（≤0 视为无前值）
        MarketIndicators seeded = MarketIndicatorsCalculator.compute(today, history, null, BALANCED);
        assertThat(seeded.activeMarketIndex()).isCloseTo(1000.0 * 2585.0 / 2400.0, within(1e-9));
        MarketIndicators corrupted = MarketIndicatorsCalculator.compute(today, history, -5.0, BALANCED);
        assertThat(corrupted.activeMarketIndex()).isCloseTo(1000.0 * 2585.0 / 2400.0, within(1e-9));

        // 无贡献者（全部缺额）→ 基线原样续算
        List<EnrichedRow> noAmounts = List.of(
                row("600519.SH", D, 10.0, 11.0, null, 1),
                row("000001.SZ", D, 10.0, 10.5, null, 0));
        MarketIndicators passthrough = MarketIndicatorsCalculator.compute(
                noAmounts, List.of(), 2000.0, BALANCED);
        assertThat(passthrough.activeMarketIndex()).isEqualTo(2000.0);
    }

    @Test
    void speculationCountsLimitUpsNearLimitsAndCaps() {
        // 涨停(×5) 1 家 + 近涨停 2 家（主板 9.5%、创业板 19%）→ 7
        List<EnrichedRow> today = List.of(
                row("600519.SH", D, 10.0, 11.0, 100.0, 1),        // 涨停（触板 streak=1）
                row("600000.SH", D, 10.0, 10.95, 100.0, 0),       // 9.5% 近涨停
                row("300001.SZ", D, 10.0, 11.9, 100.0, 0),        // 19% 近涨停（20% 板）
                row("000001.SZ", D, 10.0, 10.8, 100.0, 0));       // 8% 不足 0.9×限价
        List<EnrichedRow> history = new ArrayList<>();
        for (EnrichedRow r : today) {
            history.addAll(flatHistory(r.symbol(), D.minusDays(1), 5, 10.0, 100.0));
        }
        MarketIndicators m = MarketIndicatorsCalculator.compute(today, history, null, BALANCED);
        assertThat(m.temperature().speculationScore()).isEqualTo(7.0);

        // 封顶：21 家涨停 → 105 → 100
        List<EnrichedRow> cappedToday = new ArrayList<>();
        List<EnrichedRow> cappedHistory = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            String symbol = "6005%02d.SH".formatted(i);
            cappedToday.add(row(symbol, D, 10.0, 11.0, 100.0, 1));
            cappedHistory.addAll(flatHistory(symbol, D.minusDays(1), 5, 10.0, 100.0));
        }
        MarketIndicators capped = MarketIndicatorsCalculator.compute(
                cappedToday, cappedHistory, null, BALANCED);
        assertThat(capped.temperature().speculationScore()).isEqualTo(100.0);
    }

    @Test
    void prevCloseFallsBackToLastAvailableHistoryRowAcrossGaps() {
        // 历史缺口（D-5 与 D-2 两根）：前收取最近可得 D-2 收盘 20 → 涨幅 5% 而非 -30%
        List<EnrichedRow> history = List.of(
                row("600519.SH", D.minusDays(5), 10.0, 10.0, 100.0, 0),
                row("600519.SH", D.minusDays(2), 10.0, 20.0, 100.0, 0));
        MarketIndicators m = MarketIndicatorsCalculator.compute(
                List.of(row("600519.SH", D, 20.0, 21.0, 100.0, 0)), history, null, BALANCED);

        assertThat(m.breadth().changeKnownCount()).isEqualTo(1);
        assertThat(m.breadth().advancingCount()).isEqualTo(1);
        assertThat(m.concentration().top10PctGainShare()).isEqualTo(1.0);
        assertThat(m.activeMarketIndex()).isCloseTo(1050.0, within(1e-9));
    }

    @Test
    void historyRowsOnOrAfterTodayAreDefensivelyIgnored() {
        // 回看窗口混入当日行（如重复写入）：不进 ma 窗口、不当前收
        List<EnrichedRow> history = new ArrayList<>(
                flatHistory("600519.SH", D.minusDays(1), 60, 10.0, 100.0));
        history.add(row("600519.SH", D, 10.0, 99.0, 100.0, 0));   // 当日杂散行
        MarketIndicators m = MarketIndicatorsCalculator.compute(
                List.of(row("600519.SH", D, 10.0, 11.0, 100.0, 1)), history, null, BALANCED);

        assertThat(m.breadth().aboveMa20Count()).isEqualTo(1);
        assertThat(m.breadth().changeKnownCount()).isEqualTo(1);
        assertThat(m.breadth().advancingCount()).isEqualTo(1);
    }

    @Test
    void mixedTradeDatesInTodaySnapshotRejected() {
        List<EnrichedRow> mixed = List.of(
                row("600519.SH", D, 10.0, 11.0, 100.0, 0),
                row("000001.SZ", D.minusDays(1), 10.0, 10.5, 100.0, 0));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MarketIndicatorsCalculator.compute(mixed, List.of(), null, BALANCED));
    }
}
