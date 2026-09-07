package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.TestBars;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 连板接力真假分支（票 M2-06 AC2；语义 = builtin/limit_up_momentum.py）。
 */
class LimitUpMomentumStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final LimitUpMomentumStrategy strategy = new LimitUpMomentumStrategy();

    private StrategyWindow window(long consec, Double change) {
        return TestBars.window(SYM, List.of(TestBars.bar(SYM, D0).consec(consec, 0)
                .changePct(change).build()));
    }

    @Test
    void momentumWithBoardsHits() {
        assertThat(strategy.evaluate(window(2, 0.06), TestBars.defaults(strategy)).hit()).isTrue();
    }

    @Test
    void gatesBlock() {
        assertThat(strategy.evaluate(window(2, 0.04), TestBars.defaults(strategy)).hit()).isFalse();
        assertThat(strategy.evaluate(window(0, 0.06), TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void minBoardsParam() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("min_boards", 2);
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), raw);
        assertThat(strategy.evaluate(window(1, 0.06), p).hit()).isFalse();
        assertThat(strategy.evaluate(window(2, 0.06), p).hit()).isTrue();
    }
}
