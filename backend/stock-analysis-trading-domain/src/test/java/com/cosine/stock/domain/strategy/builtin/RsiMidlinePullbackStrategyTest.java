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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RSI 中轴回踩真假分支（票 M2-06 AC2；语义 = builtin/rsi_midline_pullback.py）。
 */
class RsiMidlinePullbackStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final RsiMidlinePullbackStrategy strategy = new RsiMidlinePullbackStrategy();

    /** 7 根 bar：RSI 序列注入（barsAgo 0..5），收盘/ma60/ma20 固定多头。 */
    private StrategyWindow window(List<Double> rsiSeries) {
        var bars = new ArrayList<StrategyBar>();
        for (int i = 0; i < rsiSeries.size(); i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(11.0)
                    .trend(11.5, 11.2, 11.0, 10.0, 1.0, 0.005)
                    .ma20(11.0)
                    .rsi14(rsiSeries.get(i)).build());
        }
        return TestBars.window(SYM, bars);
    }

    @Test
    void midlinePullbackAfterStrengthHits() {
        // 近 5 日 RSI: 70,50,50,50,50 → 昨日 70 > 65 强势记忆；今日 50 ∈ [45,60]
        StrategySignal s = strategy.evaluate(window(List.of(50.0, 70.0, 50.0, 50.0, 50.0, 50.0, 50.0)),
                TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void noStrengthMemoryBlocks() {
        StrategySignal s = strategy.evaluate(window(List.of(50.0, 50.0, 50.0, 50.0, 50.0, 50.0, 50.0)),
                TestBars.defaults(strategy));
        assertThat(s.hit()).isFalse();
    }

    @Test
    void rsiOutsideMidlineBlocks() {
        StrategySignal s = strategy.evaluate(window(List.of(50.0, 50.0, 50.0, 50.0, 50.0, 70.0, 30.0)),
                TestBars.defaults(strategy));
        assertThat(s.hit()).isFalse();   // 今日 30 < 45
    }

    @Test
    void unsupportedPeriodFailsClosed() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("rsi_period", 10);   // schema 区间内 (6..24) 但无预计算窗口
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), raw);
        assertThatThrownBy(() -> strategy.evaluate(
                        window(List.of(50.0, 70.0, 50.0, 50.0, 50.0, 50.0, 50.0)), p))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported rsi period");
    }

    @Test
    void belowMa20Exits() {
        var bars = List.of(
                TestBars.bar(SYM, D0).close(11.5).ma20(11.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(10.5).ma20(11.0).build());
        assertThat(strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy)).exit())
                .isTrue();
    }
}
