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
 * 布林突破真假分支（票 M2-06 AC2；语义 = builtin/boll_breakout.py）。
 */
class BollBreakoutStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final BollBreakoutStrategy strategy = new BollBreakoutStrategy();

    private StrategyBar bar(double close, double upper, double lower, Double volRatio) {
        return TestBars.bar(SYM, D0).close(close)
                .boll(upper, lower).volRatio5d(volRatio).build();
    }

    @Test
    void upperBreakWithVolumeHitsAndLowerBreakExits() {
        StrategyWindow w = TestBars.window(SYM, List.of(bar(11.0, 10.5, 9.5, 1.6)));
        StrategySignal s = strategy.evaluate(w, TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();

        StrategyWindow down = TestBars.window(SYM, List.of(bar(9.0, 10.5, 9.5, 0.8)));
        StrategySignal exited = strategy.evaluate(down, TestBars.defaults(strategy));
        assertThat(exited.hit()).isFalse();
        assertThat(exited.exit()).isTrue();
    }

    @Test
    void insideBandNoHit() {
        StrategyWindow w = TestBars.window(SYM, List.of(bar(10.2, 10.5, 9.5, 1.6)));
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void volumeGateTogglable() {
        StrategyWindow w = TestBars.window(SYM, List.of(bar(11.0, 10.5, 9.5, 1.0)));
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
        Map<String, Object> raw = new HashMap<>();
        raw.put("use_volume_filter", false);
        assertThat(strategy.evaluate(w, StrategyParams.of(strategy.paramsSchema(), raw)).hit())
                .isTrue();
    }
}
