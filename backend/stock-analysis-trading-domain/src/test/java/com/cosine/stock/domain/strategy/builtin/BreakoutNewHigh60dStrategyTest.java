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
 * 放量创 60 日新高真假分支（票 M2-06 AC2；语义 = builtin/breakout_new_high_60d.py）。
 */
class BreakoutNewHigh60dStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final BreakoutNewHigh60dStrategy strategy = new BreakoutNewHigh60dStrategy();

    /** 61 根 bar：前 60 根收盘 10（含一根 12 的高点），最后一根突破。 */
    private List<com.cosine.stock.domain.strategy.StrategyBar> history(double todayClose) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>(
                TestBars.closes(SYM, D0, 10, 10, 12));
        while (bars.size() < 60) {
            bars.add(TestBars.bar(SYM, D0.plusDays(bars.size())).close(10).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(60)).close(todayClose)
                .trend(9.0, 8.0, 8.0, 7.0, 1.4, 0.03).build());
        return bars;
    }

    @Test
    void breakoutWithChangeAndVolumeHits() {
        StrategyWindow w = TestBars.window(SYM, history(12.5));
        StrategySignal s = strategy.evaluate(w, TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void priorHighIsShiftedOneBar() {
        // 今日收盘 12.0 == 窗口含当日最大但未超「昨日以前」高点 12 → 不算突破
        StrategyWindow w = TestBars.window(SYM, history(12.0));
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void weakChangeOrVolumeBlocksTogglable() {
        List<com.cosine.stock.domain.strategy.StrategyBar> lowChange = history(12.5);
        lowChange.set(60, TestBars.bar(SYM, D0.plusDays(60)).close(12.5)
                .trend(9.0, 8.0, 8.0, 7.0, 1.4, 0.01).build());
        assertThat(strategy.evaluate(TestBars.window(SYM, lowChange), TestBars.defaults(strategy)).hit())
                .isFalse();

        List<com.cosine.stock.domain.strategy.StrategyBar> lowVolume = history(12.5);
        lowVolume.set(60, TestBars.bar(SYM, D0.plusDays(60)).close(12.5)
                .trend(9.0, 8.0, 8.0, 7.0, 1.0, 0.03).build());
        StrategyWindow w = TestBars.window(SYM, lowVolume);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_volume", false);
        assertThat(strategy.evaluate(w, StrategyParams.of(strategy.paramsSchema(), raw)).hit())
                .isTrue();
    }

    @Test
    void belowMa20Exits() {
        var bars = new java.util.ArrayList<>(TestBars.closes(SYM, D0, 10, 10, 12));
        while (bars.size() < 60) {
            bars.add(TestBars.bar(SYM, D0.plusDays(bars.size())).close(10).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(60)).close(7.0)
                .trend(8.0, 8.0, 8.0, 8.0, 1.0, -0.1).build());
        StrategySignal s = strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy));
        assertThat(s.exit()).isTrue();
    }
}
