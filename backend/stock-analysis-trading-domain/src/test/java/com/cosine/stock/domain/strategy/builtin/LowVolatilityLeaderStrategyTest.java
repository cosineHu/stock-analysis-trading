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
 * 低波动龙头真假分支（票 M2-06 AC2；语义 = builtin/low_volatility_leader.py）。
 */
class LowVolatilityLeaderStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final LowVolatilityLeaderStrategy strategy = new LowVolatilityLeaderStrategy();

    /** 21 根 bar 收盘序列：线性缓涨 → momentum20 &gt; 0、年化波动低。 */
    private StrategyWindow window(java.util.List<Double> closes, Double ma20Today) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < closes.size() - 1; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(closes.get(i)).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(closes.size() - 1)).close(closes.getLast())
                .ma20(ma20Today).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void calmUptrendAboveMa20Hits() {
        var closes = new java.util.ArrayList<Double>();
        for (int i = 0; i < 21; i++) {
            closes.add(10.0 + i * 0.05);   // 日收益 ~0.5%，年化波动 ~7% < 30%
        }
        StrategyWindow w = window(closes, 10.0);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isTrue();
    }

    @Test
    void volatileSeriesBlocksVolatilityGate() {
        var closes = new java.util.ArrayList<Double>();
        for (int i = 0; i < 21; i++) {
            closes.add(i % 2 == 0 ? 10.0 + 0.5 : 10.0 - 0.5);   // 剧烈震荡
        }
        closes.set(20, 12.0);   // 保持 20 日动量为正且站上 ma20
        StrategyWindow w = window(closes, 10.0);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void downtrendBlocksMomentumGateTogglable() {
        var closes = new java.util.ArrayList<Double>();
        for (int i = 0; i < 21; i++) {
            closes.add(12.0 - i * 0.05);   // 缓跌：momentum20 < 0
        }
        StrategyWindow w = window(closes, 10.0);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_positive_momentum", false);
        assertThat(strategy.evaluate(w, StrategyParams.of(strategy.paramsSchema(), raw)).hit())
                .isTrue();
    }

    @Test
    void belowMa20Blocks() {
        var closes = new java.util.ArrayList<Double>();
        for (int i = 0; i < 21; i++) {
            closes.add(10.0 + i * 0.05);
        }
        StrategyWindow w = window(closes, 12.0);   // ma20 高于收盘
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
    }
}
