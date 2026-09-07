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
 * 新低反转真假分支（票 M2-06 AC2；语义 = builtin/n_day_low_reversal.py）。
 */
class NDayLowReversalStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final NDayLowReversalStrategy strategy = new NDayLowReversalStrategy();

    /** 61 根 bar：前 60 根缓降到 10.5，今日低点反转 bar（OHLC 可调）。 */
    private StrategyWindow window(double open, double close, Double volRatio) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 60; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(11.0 - i * 0.01).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(60)).ohlc(open, Math.max(open, close) + 0.2,
                Math.min(open, close) - 0.3, close).volRatio5d(volRatio).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void bullishReversalAtLowHits() {
        // 前日最低收盘 10.5（第 60 根 11.0−59×0.01=10.41）→ 今日 close 10.4 即 60 日新低
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 60; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(11.0 - i * 0.01).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(60)).ohlc(10.0, 10.8, 9.9, 10.4)
                .volRatio5d(1.6).build());
        StrategySignal s = strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void bearishCandleOrLowVolumeBlocks() {
        assertThat(strategy.evaluate(window(10.5, 10.4, 1.6), TestBars.defaults(strategy)).hit())
                .isFalse();   // 收阴
        assertThat(strategy.evaluate(window(10.0, 10.4, 1.2), TestBars.defaults(strategy)).hit())
                .isFalse();   // 量比 1.2 < 1.5
    }

    @Test
    void nDayLowToggle() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_n_day_low", false);
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), raw);
        // 非新低（close 高于前 60 日最低）也可因其余条件成立
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 60; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(9.0).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(60)).ohlc(10.0, 10.8, 9.9, 10.4)
                .volRatio5d(1.6).build());
        assertThat(strategy.evaluate(TestBars.window(SYM, bars), p).hit()).isTrue();
        assertThat(strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy)).hit())
                .isFalse();
    }

    @Test
    void ma20BreakdownExits() {
        var bars = List.of(
                TestBars.bar(SYM, D0).close(10.5).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9.5).ma20(10.0).build());
        assertThat(strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy)).exit())
                .isTrue();
    }
}
