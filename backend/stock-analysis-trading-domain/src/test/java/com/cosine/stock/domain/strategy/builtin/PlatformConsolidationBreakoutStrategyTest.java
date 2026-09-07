package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.TestBars;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 平台整理突破真假分支（票 M2-06 AC2；语义 = builtin/platform_consolidation_breakout.py）。
 */
class PlatformConsolidationBreakoutStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final PlatformConsolidationBreakoutStrategy strategy =
            new PlatformConsolidationBreakoutStrategy();

    /** 11 根 bar：前 10 根窄幅平台 high 10.2 / low 9.8；今日 bar 可调。 */
    private StrategyWindow window(double todayHigh, double todayLow, double todayClose,
                                  Double volRatio) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 10; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).ohlc(10.0, 10.2, 9.8, 10.0).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(10)).ohlc(10.0, todayHigh, todayLow, todayClose)
                .trend(null, null, 10.2, null, volRatio, null).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void tightPlatformBreakoutHits() {
        // 平台振幅 (10.2−9.8)/10×100 = 4% ≤ 8%；close 10.5 > priorHigh 10.2；量比 1.6
        StrategySignal s = strategy.evaluate(window(10.6, 9.9, 10.5, 1.6), TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void widePriorRangeBlocks() {
        // 昨日 bar 拉宽平台：prior high 11 → 振幅 12% > 8%
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 9; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).ohlc(10.0, 10.2, 9.8, 10.0).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(9)).ohlc(10.0, 11.0, 9.8, 10.0).build());
        bars.add(TestBars.bar(SYM, D0.plusDays(10)).ohlc(10.0, 11.1, 9.9, 10.5)
                .volRatio5d(1.6).build());
        assertThat(strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy)).hit())
                .isFalse();
    }

    @Test
    void noBreakoutOrLowVolumeBlocks() {
        assertThat(strategy.evaluate(window(10.6, 9.9, 10.1, 1.6), TestBars.defaults(strategy)).hit())
                .isFalse();   // 收盘未过 priorHigh
        assertThat(strategy.evaluate(window(10.6, 9.9, 10.5, 1.4), TestBars.defaults(strategy)).hit())
                .isFalse();   // 量比 1.4 < 1.5
        // 无放量字段时 hit 用例的 exit 通道仍为假（10.5 > ma20 10.2）
        StrategySignal s = strategy.evaluate(window(10.6, 9.9, 10.5, 1.6), TestBars.defaults(strategy));
        assertThat(s.exit()).isFalse();
    }

    @Test
    void belowMa20Exits() {
        StrategyWindow w = window(10.6, 9.9, 9.5, 1.6);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).exit()).isTrue();
    }
}
