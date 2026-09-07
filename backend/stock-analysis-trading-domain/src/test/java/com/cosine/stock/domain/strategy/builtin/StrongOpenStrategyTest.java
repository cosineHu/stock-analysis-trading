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
 * 强势高开真假分支（票 M2-06 AC2；语义 = builtin/strong_open.py）。
 */
class StrongOpenStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final StrongOpenStrategy strategy = new StrongOpenStrategy();

    private StrategyWindow window(double prevClose, double open, double close, Double change) {
        return TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(prevClose).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).ohlc(open, Math.max(open, close) + 0.1,
                                Math.min(open, close) - 0.1, close)
                        .ma20(10.0).changePct(change).build()));
    }

    @Test
    void strongGapWithBullishCloseHits() {
        // 昨收 10 → 高开 10.5 (>10.3)；收 10.8 > 开；涨幅 8% > 3%
        StrategySignal s = strategy.evaluate(window(10.0, 10.5, 10.8, 0.08),
                TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void eachGateBlocks() {
        assertThat(strategy.evaluate(window(10.0, 10.2, 10.4, 0.04),
                TestBars.defaults(strategy)).hit()).isFalse();   // 高开 2% ≤ 3%
        assertThat(strategy.evaluate(window(10.0, 10.5, 10.3, 0.03),
                TestBars.defaults(strategy)).hit()).isFalse();   // 收盘 < 开盘
        assertThat(strategy.evaluate(window(10.0, 10.5, 10.8, 0.02),
                TestBars.defaults(strategy)).hit()).isFalse();   // 涨幅 2% ≤ 3%
        assertThat(strategy.evaluate(window(10.0, 10.5, 10.8, null),
                TestBars.defaults(strategy)).hit()).isFalse();   // change 缺失 fail-closed
    }

    @Test
    void gapToggle() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("use_open_gap_filter", false);
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), raw);
        assertThat(strategy.evaluate(window(10.0, 10.1, 10.4, 0.04), p).hit()).isTrue();
    }

    @Test
    void ma20BreakdownExits() {
        StrategyWindow w = window(10.5, 10.5, 9.5, -0.05);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).exit()).isTrue();
    }
}
