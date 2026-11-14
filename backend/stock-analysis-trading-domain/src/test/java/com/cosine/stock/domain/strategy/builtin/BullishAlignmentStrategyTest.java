package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.TestBars;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 均线多头真假分支（票 M2-06 AC2；语义 = builtin/bullish_alignment.py）。
 */
class BullishAlignmentStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final BullishAlignmentStrategy strategy = new BullishAlignmentStrategy();

    /** 22 根 bar：21 根收盘序列（momentum20 需 21 根有效 bar）+ 今日多头排列注入。 */
    private StrategyWindow window(double[] closes, double ma5, double ma10,
                                  double ma20, double ma60) {
        var bars = new ArrayList<StrategyBar>();
        for (int i = 0; i < 21; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(closes[i]).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(21)).close(closes[21])
                .trend(ma5, ma10, ma20, ma60, 1.0, 0.005).build());
        return TestBars.window(SYM, bars);
    }

    private double[] series(double step) {
        double[] closes = new double[22];
        for (int i = 0; i < 22; i++) {
            closes[i] = 10.0 + i * step;
        }
        return closes;
    }

    @Test
    void alignedWithPositiveMomentumHits() {
        StrategySignal s = strategy.evaluate(window(series(0.05), 10.8, 10.5, 10.2, 10.0),
                TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
    }

    @Test
    void brokenAlignmentNoHit() {
        // ma5 < ma10 → 排列破坏
        StrategySignal s = strategy.evaluate(window(series(0.05), 10.4, 10.5, 10.2, 10.0),
                TestBars.defaults(strategy));
        assertThat(s.hit()).isFalse();
    }

    @Test
    void negativeMomentumBlocksTogglable() {
        StrategyWindow w = window(series(-0.05), 10.8, 10.5, 10.2, 10.0);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_positive_momentum", false);
        assertThat(strategy.evaluate(w, StrategyParams.of(strategy.paramsSchema(), raw)).hit())
                .isTrue();
    }

    @Test
    void maDeadOrBreakdownExits() {
        // ma5 下穿 ma20 → 出场
        StrategyWindow dead = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(11).trend(10.3, 10.2, 10.0, 9.0, 1.0, 0.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(11).trend(9.9, 10.2, 10.0, 9.0, 1.0, -0.01).build()));
        assertThat(strategy.evaluate(dead, TestBars.defaults(strategy)).exit()).isTrue();
        // 收盘跌破 ma20（昨收在上方）→ 出场
        StrategyWindow breakdown = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(10.5).trend(10.3, 10.2, 10.0, 9.0, 1.0, 0.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9.5).trend(10.3, 10.2, 10.0, 9.0, 1.0, -0.01).build()));
        assertThat(strategy.evaluate(breakdown, TestBars.defaults(strategy)).exit()).isTrue();
    }
}
