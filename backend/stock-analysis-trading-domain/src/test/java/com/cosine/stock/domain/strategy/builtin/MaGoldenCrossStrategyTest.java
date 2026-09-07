package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.StrategyBar;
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
 * MA 金叉真假分支（票 M2-06 AC2；语义 = builtin/ma_golden_cross.py）。
 */
class MaGoldenCrossStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final MaGoldenCrossStrategy strategy = new MaGoldenCrossStrategy();

    private StrategyBar bar(LocalDate d, double ma5, double ma20, Double volRatio) {
        return TestBars.bar(SYM, d).close(10.5)
                .trend(ma5, 10.2, ma20, 10.0, volRatio, 0.01)
                .build();
    }

    @Test
    void goldenCrossWithVolumeAndMa60Hits() {
        StrategyWindow w = TestBars.window(SYM, List.of(
                bar(D0, 9.9, 10.0, 1.3),      // MA5 在下
                bar(D0.plusDays(1), 10.1, 10.0, 1.3)));  // 上穿
        StrategySignal s = strategy.evaluate(w, TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void noCrossNoHit() {
        StrategyWindow w = TestBars.window(SYM, List.of(
                bar(D0, 10.1, 10.0, 1.3),     // 已在上（无交叉）
                bar(D0.plusDays(1), 10.2, 10.0, 1.3)));
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void lowVolumeBlocksAndToggleRestores() {
        StrategyWindow bars = TestBars.window(SYM, List.of(
                bar(D0, 9.9, 10.0, 1.0),
                bar(D0.plusDays(1), 10.1, 10.0, 1.0)));
        assertThat(strategy.evaluate(bars, TestBars.defaults(strategy)).hit()).isFalse();

        Map<String, Object> raw = new HashMap<>();
        raw.put("use_volume_filter", false);
        StrategyParams noVolume = StrategyParams.of(strategy.paramsSchema(), raw);
        assertThat(strategy.evaluate(bars, noVolume).hit()).isTrue();
    }

    @Test
    void belowMa60BlocksAndDeadCrossExits() {
        StrategyWindow w = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(9.0)
                        .trend(9.9, 9.5, 10.0, 10.0, 1.3, 0.01).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9.0)
                        .trend(10.1, 9.5, 10.0, 10.0, 1.3, 0.01).build()));
        // 金叉成立但收盘 < MA60 → 不入场
        StrategySignal s = strategy.evaluate(w, TestBars.defaults(strategy));
        assertThat(s.hit()).isFalse();

        // 死叉（ma5 下穿 ma20）→ 出场
        StrategyWindow dead = TestBars.window(SYM, List.of(
                bar(D0, 10.1, 10.0, 1.3),
                bar(D0.plusDays(1), 9.9, 10.0, 1.3)));
        assertThat(strategy.evaluate(dead, TestBars.defaults(strategy)).exit()).isTrue();
    }
}
