package com.cosine.stock.domain.strategy;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 窗口派生特征（票 M2-06）：matrix_feature 语义镜像——全窗滚动不满返回 NaN、
 * fmin/fmax 忽略 NaN 部分累积、NaN 比较恒假（fail-closed）。
 */
class WindowFeaturesTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private static final String SYM = "600000.SH";

    private static StrategyBar bar(LocalDate date, double open, double high, double low, double close) {
        return TestBars.bar(SYM, date).ohlc(open, high, low, close).build();
    }

    @Test
    void momentumMatchesCloseRatioAndFailsClosed() {
        List<StrategyBar> bars = List.of(
                bar(D0, 10, 10, 10, 10),
                bar(D0.plusDays(1), 10, 10, 10, 11),
                bar(D0.plusDays(2), 10, 10, 10, 12));
        StrategyWindow w = TestBars.window(SYM, bars);
        // float32 镜像精度（TSP matrix_feature 在 float32 上运算）
        assertThat(WindowFeatures.momentum(w, 1))
                .isCloseTo(12.0 / 11.0 - 1, within(1e-6));
        assertThat(WindowFeatures.momentum(w, 2))
                .isCloseTo(12.0 / 10.0 - 1, within(1e-6));
        // 窗口不足 → NaN；NaN > 0 恒假
        assertThat(WindowFeatures.momentum(w, 3)).isNaN();
        assertThat(WindowFeatures.momentum(w, 3) > 0).isFalse();
    }

    @Test
    void rollingCloseMaxMinRequireFullWindow() {
        List<StrategyBar> bars = new ArrayList<>(List.of(
                bar(D0, 10, 10, 9, 10),
                bar(D0.plusDays(1), 10, 10, 9, 12),
                bar(D0.plusDays(2), 10, 10, 9, 11)));
        StrategyWindow w = TestBars.window(SYM, bars);
        assertThat(WindowFeatures.rollingCloseMax(w, 3)).isEqualTo(12);
        assertThat(WindowFeatures.rollingCloseMin(w, 3)).isEqualTo(10);
        assertThat(WindowFeatures.rollingCloseMax(w, 4)).isNaN();
        assertThat(WindowFeatures.priorRollingCloseMax(w, 2)).isEqualTo(12);
        assertThat(WindowFeatures.priorRollingCloseMax(w, 3)).isNaN();
    }

    @Test
    void annualVol20ScalesDailyStdBySqrt252() {
        // 21 根 bar：日收益恒等 r → 样本 std = 0 → 年化 0
        List<StrategyBar> bars = new ArrayList<>();
        double close = 100.0;
        for (int i = 0; i < 21; i++) {
            close = i == 0 ? 100.0 : close * 1.01;
            bars.add(bar(D0.plusDays(i), 10, 10, 9, close));
        }
        StrategyWindow w = TestBars.window(SYM, bars);
        // float32 镜像：日收益 float32 取整 → 恒定比率序列的标准差为 float32 噪声级
        assertThat(WindowFeatures.annualVol20(w)).isCloseTo(0.0, within(1e-5));
        assertThat(WindowFeatures.annualVol20(TestBars.window(SYM, bars.subList(0, 20)))).isNaN();
    }

    @Test
    void closePositionZeroRangeIsNaN() {
        StrategyBar flat = TestBars.bar(SYM, D0).ohlc(10, 10, 10, 10).build();
        assertThat(WindowFeatures.closePosition(flat)).isNaN();
        StrategyBar bar = TestBars.bar(SYM, D0).ohlc(10, 12, 8, 11).build();
        assertThat(WindowFeatures.closePosition(bar)).isCloseTo(0.75, within(1e-12));
    }

    @Test
    void limitUpCountCountsConsecPositiveBars() {
        List<StrategyBar> bars = List.of(
                TestBars.bar(SYM, D0).consec(0, 0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).consec(1, 0).build(),
                TestBars.bar(SYM, D0.plusDays(2)).consec(2, 0).build(),
                TestBars.bar(SYM, D0.plusDays(3)).consec(0, 0).build());
        StrategyWindow w = TestBars.window(SYM, bars);
        assertThat(WindowFeatures.limitUpCount(w, 4)).isEqualTo(2);
        assertThat(WindowFeatures.limitUpCount(w, 2)).isEqualTo(1);   // 近 2 日 consec = 2,0 → 1 天
        assertThat(WindowFeatures.limitUpCount(w, 5)).isNaN();
    }

    @Test
    void nanMinNanMaxMirrorNumpyFminFmax() {
        assertThat(WindowFeatures.nanMin(Double.NaN, 3)).isEqualTo(3);
        assertThat(WindowFeatures.nanMin(5, Double.NaN)).isEqualTo(5);
        assertThat(WindowFeatures.nanMin(Double.NaN, Double.NaN)).isNaN();
        assertThat(WindowFeatures.nanMax(Double.NaN, 3)).isEqualTo(3);
        assertThat(WindowFeatures.nanMax(5, Double.NaN)).isEqualTo(5);
        assertThat(WindowFeatures.nanMax(Double.NaN, Double.NaN)).isNaN();
    }

    @Test
    void priorExtremeOverHighLowIgnoresMissingBars() {
        List<StrategyBar> bars = List.of(
                bar(D0, 10, 12, 8, 10),
                bar(D0.plusDays(1), 10, 13, 9, 11),
                bar(D0.plusDays(2), 10, 11, 8.5, 10.5));
        StrategyWindow w = TestBars.window(SYM, bars);
        assertThat(WindowFeatures.maxOverPriorHighs(w, 2)).isEqualTo(13);
        assertThat(WindowFeatures.minOverPriorLows(w, 2)).isEqualTo(8);
        assertThat(WindowFeatures.minOverPriorCloses(w, 2)).isEqualTo(10);
    }

    @Test
    void ma20BreakdownCrossNeedsBothSides() {
        List<StrategyBar> bars = List.of(
                TestBars.bar(SYM, D0).close(12).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9).ma20(10.0).build());
        assertThat(WindowFeatures.ma20BreakdownCross(TestBars.window(SYM, bars))).isTrue();
        List<StrategyBar> oneBar = List.of(TestBars.bar(SYM, D0).close(9).ma20(10.0).build());
        // 昨侧 NaN → 交叉不成立（fail-closed）
        assertThat(WindowFeatures.ma20BreakdownCross(TestBars.window(SYM, oneBar))).isFalse();
    }
}
