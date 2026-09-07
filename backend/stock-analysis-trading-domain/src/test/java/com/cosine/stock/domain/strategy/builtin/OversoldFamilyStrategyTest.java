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
 * 超跌反弹/超跌反转真假分支（票 M2-06 AC2；语义 = builtin/oversold_bounce.py、
 * builtin/oversold_reversal.py——同族 RSI14 阈值策略，双测合一）。
 */
class OversoldFamilyStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final OversoldBounceStrategy bounce = new OversoldBounceStrategy();
    private final OversoldReversalStrategy reversal = new OversoldReversalStrategy();

    private StrategyWindow window(double open, double close, Double rsi14,
                                  Double change, Double volRatio, Double ma5) {
        return TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(10).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).ohlc(open, Math.max(open, close) + 0.1,
                                Math.min(open, close) - 0.1, close)
                        .ma20(10.0).ma5(ma5).rsi14(rsi14).changePct(change).volRatio5d(volRatio)
                        .build()));
    }

    @Test
    void oversoldBounceHits() {
        // RSI 25 < 30 + 收阳 + 量比 1.3 ≥ 1.2
        StrategySignal s = bounce.evaluate(window(10.0, 10.3, 25.0, 0.02, 1.3, 10.2),
                TestBars.defaults(bounce));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void oversoldBounceGatesBlock() {
        assertThat(bounce.evaluate(window(10.0, 10.3, 35.0, 0.02, 1.3, 10.2),
                TestBars.defaults(bounce)).hit()).isFalse();   // RSI 35 ≥ 30
        assertThat(bounce.evaluate(window(10.3, 10.0, 25.0, -0.02, 1.3, 10.2),
                TestBars.defaults(bounce)).hit()).isFalse();   // 收阴
        assertThat(bounce.evaluate(window(10.0, 10.3, 25.0, 0.02, 1.1, 10.2),
                TestBars.defaults(bounce)).hit()).isFalse();   // 量比 1.1 < 1.2
    }

    @Test
    void oversoldReversalHits() {
        // RSI 25 + 涨幅 2% > 1% + 收盘 > MA5
        StrategySignal s = reversal.evaluate(window(10.0, 10.3, 25.0, 0.02, 1.0, 10.2),
                TestBars.defaults(reversal));
        assertThat(s.hit()).isTrue();
    }

    @Test
    void oversoldReversalGatesBlock() {
        assertThat(reversal.evaluate(window(10.0, 10.3, 25.0, 0.005, 1.0, 10.2),
                TestBars.defaults(reversal)).hit()).isFalse();   // 涨幅 0.5% ≤ 1%
        assertThat(reversal.evaluate(window(10.0, 10.3, 25.0, 0.02, 1.0, 10.5),
                TestBars.defaults(reversal)).hit()).isFalse();   // 收盘 < MA5
    }

    @Test
    void rsiToggleAndMa20Exit() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("use_rsi_filter", false);
        StrategyParams p = StrategyParams.of(bounce.paramsSchema(), raw);
        assertThat(bounce.evaluate(window(10.0, 10.3, 60.0, 0.02, 1.3, 10.2), p).hit()).isTrue();

        StrategyWindow breakdown = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(10.5).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9.5).ma20(10.0).build()));
        assertThat(bounce.evaluate(breakdown, TestBars.defaults(bounce)).exit()).isTrue();
        assertThat(reversal.evaluate(breakdown, TestBars.defaults(reversal)).exit()).isTrue();
    }
}
