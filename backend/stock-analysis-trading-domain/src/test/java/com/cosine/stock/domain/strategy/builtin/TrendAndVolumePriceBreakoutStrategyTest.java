package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.TestBars;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 趋势突破 / 量价齐升真假分支（票 M2-06 AC2；语义 = builtin/trend_breakout.py、
 * builtin/volume_price_surge.py——双测合一）。
 */
class TrendAndVolumePriceBreakoutStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final TrendBreakoutStrategy trend = new TrendBreakoutStrategy();
    private final VolumePriceSurgeStrategy volumePrice = new VolumePriceSurgeStrategy();

    private StrategyWindow trendWindow(double todayClose, Double volRatio) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i <= 60; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.0 + i * 0.02)
                    .trend(11.0, 10.8, 10.5, 10.0, volRatio, 0.01).build());
        }
        bars.set(60, TestBars.bar(SYM, D0.plusDays(60)).close(todayClose)
                .trend(11.0, 10.8, 10.5, 10.0, volRatio, 0.01).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void trendBreakoutAtSixtyDayHighHits() {
        // 60 根收盘最高 = 10.0+59×0.02 = 11.18 → 今日 11.2 创新高（≥）；> ma60(10.0)；量比 2.1
        StrategySignal s = trend.evaluate(trendWindow(11.2, 2.1), TestBars.defaults(trend));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void trendBreakoutGates() {
        assertThat(trend.evaluate(trendWindow(11.1, 2.1), TestBars.defaults(trend)).hit())
                .isFalse();   // 未创 60 日新高
        assertThat(trend.evaluate(trendWindow(11.2, 1.5), TestBars.defaults(trend)).hit())
                .isFalse();   // 量比 1.5 < 2.0
        assertThat(trend.evaluate(trendWindow(9.0, 2.1), TestBars.defaults(trend)).hit())
                .isFalse();   // 收盘 < ma60
    }

    @Test
    void volumePriceSurgeNeedsCross() {
        // 昨收 11.18 > 昨 ma20 10.5 → 今日已在上方、非上穿 → 不中
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i <= 60; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.0 + i * 0.02)
                    .trend(11.0, 10.8, 10.5, 10.0, 2.1, 0.01).build());
        }
        bars.set(60, TestBars.bar(SYM, D0.plusDays(60)).ohlc(11.0, 11.5, 10.9, 11.2)
                .trend(11.0, 10.8, 10.5, 10.0, 2.1, 0.01).build());
        StrategyWindow w = TestBars.window(SYM, bars);
        assertThat(volumePrice.evaluate(w, TestBars.defaults(volumePrice)).hit()).isFalse();

        // 构造真上穿：昨收在 ma20 下方、今收上方
        var cross = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        cross.add(TestBars.bar(SYM, D0).close(9.5).trend(9.6, 9.8, 10.0, 9.0, 2.1, -0.01).build());
        cross.add(TestBars.bar(SYM, D0.plusDays(1)).ohlc(10.1, 10.6, 10.0, 10.5)
                .trend(10.2, 9.9, 10.0, 9.0, 2.1, 0.01).build());
        StrategyWindow cw = TestBars.window(SYM, cross);
        StrategySignal s = volumePrice.evaluate(cw, TestBars.defaults(volumePrice));
        assertThat(s.hit()).isTrue();
    }

    @Test
    void volumePriceGatesAndBreakdownExit() {
        // 量比不足
        var cross = List.of(
                TestBars.bar(SYM, D0).close(9.5).trend(9.6, 9.8, 10.0, 9.0, 2.1, -0.01).build(),
                TestBars.bar(SYM, D0.plusDays(1)).ohlc(10.1, 10.6, 10.0, 10.5)
                        .trend(10.2, 9.9, 10.0, 9.0, 1.0, 0.01).build());
        assertThat(volumePrice.evaluate(TestBars.window(SYM, cross), TestBars.defaults(volumePrice)).hit())
                .isFalse();

        // 收阴
        var bearish = List.of(
                TestBars.bar(SYM, D0).close(10.5).trend(9.6, 9.8, 10.0, 9.0, 2.1, -0.01).build(),
                TestBars.bar(SYM, D0.plusDays(1)).ohlc(10.4, 10.6, 10.0, 10.2)
                        .trend(10.2, 9.9, 10.0, 9.0, 2.1, 0.01).build());
        assertThat(volumePrice.evaluate(TestBars.window(SYM, bearish), TestBars.defaults(volumePrice)).hit())
                .isFalse();

        // 跌破出场
        var breakdown = List.of(
                TestBars.bar(SYM, D0).close(10.5).trend(10.6, 10.5, 10.0, 9.0, 1.0, 0.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9.5)
                        .trend(10.6, 10.5, 10.0, 9.0, 1.0, -0.01).build());
        StrategySignal s = volumePrice.evaluate(TestBars.window(SYM, breakdown),
                TestBars.defaults(volumePrice));
        assertThat(s.exit()).isTrue();
        assertThat(trend.evaluate(TestBars.window(SYM, breakdown), TestBars.defaults(trend)).exit())
                .isTrue();
    }

    @Test
    void highRequirementToggle() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_n_day_high", false);
        StrategyParams p = StrategyParams.of(trend.paramsSchema(), raw);
        assertThat(trend.evaluate(trendWindow(11.1, 2.1), p).hit()).isTrue();
    }
}
