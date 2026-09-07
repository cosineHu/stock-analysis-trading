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
 * 长下影反击真假分支（票 M2-06 AC2；语义 = builtin/long_lower_shadow_reversal.py）。
 *
 * <p>窗口：前 6 根收盘 11（今收 10.3 → momentum5 = 10.3/11−1 ≈ −6.4% ≤ −5%）；
 * 今日 bar 形态可调。
 */
class LongLowerShadowReversalStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final LongLowerShadowReversalStrategy strategy = new LongLowerShadowReversalStrategy();

    /** 今日 bar：open=close=body，给定 low/high → 下影 = (body−low)/昨收(10.8)×100。 */
    private StrategyWindow window(double body, double low, double high, Double volRatio) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>(
                TestBars.closes(SYM, D0, 11, 11, 11, 11, 11, 10.8));
        bars.add(TestBars.bar(SYM, D0.plusDays(6)).ohlc(body, high, low, body)
                .volRatio5d(volRatio).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void longShadowWithOversoldVolumeAndUpperCloseHits() {
        // body 10.3、low 9.0 → 下影 ≈ 12% ≥ 3%；close_position = (10.3−9)/(10.5−9) ≈ 0.87
        StrategySignal s = strategy.evaluate(window(10.3, 9.0, 10.5, 1.3), TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void shortShadowBlocks() {
        // low 10.25 → 下影 ≈ 0.5% < 3%
        assertThat(strategy.evaluate(window(10.3, 10.25, 10.5, 1.3), TestBars.defaults(strategy)).hit())
                .isFalse();
    }

    @Test
    void volumeGateBlocks() {
        assertThat(strategy.evaluate(window(10.3, 9.0, 10.5, 1.1), TestBars.defaults(strategy)).hit())
                .isFalse();   // 量比 1.1 < 1.2 硬阈值
    }

    @Test
    void closeInLowerHalfBlockedUnlessRecoveryOff() {
        // body 9.4：close_position = (9.4−9)/(10.5−9) ≈ 0.27 < 0.5
        assertThat(strategy.evaluate(window(9.4, 9.0, 10.5, 1.3), TestBars.defaults(strategy)).hit())
                .isFalse();
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_recovery", false);
        assertThat(strategy.evaluate(window(9.4, 9.0, 10.5, 1.3),
                StrategyParams.of(strategy.paramsSchema(), raw)).hit()).isTrue();
    }

    @Test
    void belowMa5Exits() {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>(
                TestBars.closes(SYM, D0, 11, 11, 11, 11, 11, 10.8));
        bars.add(TestBars.bar(SYM, D0.plusDays(6)).ohlc(10.3, 10.5, 9.0, 10.3)
                .ma5(10.5).volRatio5d(1.3).build());
        StrategySignal s = strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy));
        assertThat(s.exit()).isTrue();
    }
}
