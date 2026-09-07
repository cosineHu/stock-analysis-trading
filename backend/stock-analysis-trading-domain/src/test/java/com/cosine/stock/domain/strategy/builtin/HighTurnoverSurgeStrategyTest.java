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
 * 高换手拉升真假分支（票 M2-06 AC2；语义 = builtin/high_turnover_surge.py）。
 */
class HighTurnoverSurgeStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final HighTurnoverSurgeStrategy strategy = new HighTurnoverSurgeStrategy();

    private StrategyWindow window(Double turnover, Double change) {
        return TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(10).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(10.4).ma20(10.0)
                        .turnoverRate(turnover).changePct(change).build()));
    }

    @Test
    void highTurnoverWithChangeHits() {
        assertThat(strategy.evaluate(window(6.0, 0.04), TestBars.defaults(strategy)).hit())
                .isTrue();
    }

    @Test
    void gatesBlock() {
        assertThat(strategy.evaluate(window(4.5, 0.04), TestBars.defaults(strategy)).hit())
                .isFalse();   // 换手 4.5% ≤ 5%
        assertThat(strategy.evaluate(window(6.0, 0.02), TestBars.defaults(strategy)).hit())
                .isFalse();   // 涨幅 2% ≤ 3%
        assertThat(strategy.evaluate(window(null, 0.04), TestBars.defaults(strategy)).hit())
                .isFalse();   // 换手缺失 fail-closed
    }

    @Test
    void turnoverToggle() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("use_turnover_filter", false);
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), raw);
        assertThat(strategy.evaluate(window(null, 0.04), p).hit()).isTrue();
    }

    @Test
    void ma20BreakdownExits() {
        StrategyWindow w = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(10.5).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9.5).ma20(10.0).build()));
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).exit()).isTrue();
    }
}
