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
 * MACD 零下回升真假分支（票 M2-06 AC2；语义 = builtin/macd_below_zero_revival.py）。
 *
 * <p>DIF 取注入的 macd 列（.py 读 matrix macd_dif）；新低 = 收盘 ≤ 前 20 日
 * （fmin 部分语义）最低收盘。
 */
class MacdBelowZeroRevivalStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final MacdBelowZeroRevivalStrategy strategy = new MacdBelowZeroRevivalStrategy();

    /** 12 根 bar：收盘缓降后今日新低 9.0；DIF 零下注入（今日/10 日前=第 2 根）。 */
    private StrategyWindow window(double todayClose, double difToday, double difTenAgo, double ma20) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 10; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.5 - i * 0.05)
                    .macd(i == 1 ? difTenAgo : -0.8, -0.6).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(10)).close(9.5).macd(-0.8, -0.6).build());
        bars.add(TestBars.bar(SYM, D0.plusDays(11)).close(todayClose)
                .macd(difToday, -0.6).ma20(ma20).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void newLowWithRisingNegativeDifHits() {
        StrategyWindow w = window(9.0, -0.5, -0.8, 8.0);
        StrategySignal s = strategy.evaluate(w, TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void fallingDifOrPositiveDifOrNoNewLowBlocks() {
        // DIF 仍在回落（10 日前 −0.4 > 今 −0.5 → dif > past 不成立）
        assertThat(strategy.evaluate(window(9.0, -0.5, -0.4, 8.0), TestBars.defaults(strategy)).hit())
                .isFalse();
        // DIF 非零下
        assertThat(strategy.evaluate(window(9.0, 0.1, -0.8, 8.0), TestBars.defaults(strategy)).hit())
                .isFalse();
        // 未创新低（前 10 日最低 9.6？今日 9.7 高于其上）
        assertThat(strategy.evaluate(window(9.7, -0.5, -0.8, 8.0), TestBars.defaults(strategy)).hit())
                .isFalse();
    }

    @Test
    void partialHistoryStillComputesPriorMinLikeFmin() {
        // 仅 6 根：fmin 部分语义——prior_min 取可得 5 根的最小值 9.6，今日 9.0 ≤ → 新低成立
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        double[] closes = {10.0, 9.9, 9.8, 9.7, 9.6, 9.0};
        for (int i = 0; i < closes.length; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(closes[i])
                    .macd(i == 0 ? -0.8 : -0.6, -0.5).build());
        }
        StrategyWindow w = TestBars.window(SYM, bars);
        // revive_days=10（schema 下限内）越界窗口 → dif(10)=NaN → 比较 false → entry false
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
        // 收缩 revive_days 至窗口内后命中
        Map<String, Object> raw = new HashMap<>();
        raw.put("revive_days", 5);
        assertThat(strategy.evaluate(w, StrategyParams.of(strategy.paramsSchema(), raw)).hit())
                .isTrue();
    }

    @Test
    void difCrossAboveZeroExits() {
        // 今日 dif 0.2 > 0，昨 dif −0.1 ≤ 0 → 出场
        var bars = List.of(
                TestBars.bar(SYM, D0).close(10.0).macd(-0.1, -0.6).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(10.0).macd(0.2, -0.6).build());
        StrategyWindow w = TestBars.window(SYM, bars);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).exit()).isTrue();
    }
}
