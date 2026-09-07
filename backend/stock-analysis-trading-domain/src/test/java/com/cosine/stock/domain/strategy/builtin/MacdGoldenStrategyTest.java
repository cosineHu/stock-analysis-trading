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
 * MACD 金叉放量真假分支（票 M2-06 AC2；语义 = builtin/macd_golden.py——
 * 策略内从收盘自算 EMA12/26/dif/dea，金叉 = dif 上穿 dea）。
 */
class MacdGoldenStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final MacdGoldenStrategy strategy = new MacdGoldenStrategy();

    /** 26 根平价 bar（dif=dea=0）+ 最后一根跳涨（dif 上穿 dea）。 */
    private StrategyWindow jumpWindow(Double volRatio, double lastClose) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 25; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.0).volRatio5d(volRatio).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(25)).close(lastClose).volRatio5d(volRatio).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void goldenCrossWithVolumeHits() {
        StrategySignal s = strategy.evaluate(jumpWindow(1.6, 12.0), TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void flatSeriesNoCross() {
        StrategySignal s = strategy.evaluate(jumpWindow(1.6, 10.0), TestBars.defaults(strategy));
        assertThat(s.hit()).isFalse();   // dif == dea → 无上穿
        assertThat(s.exit()).isFalse();
    }

    @Test
    void lowVolumeBlocksTogglable() {
        StrategyWindow w = jumpWindow(1.0, 12.0);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
        Map<String, Object> raw = new HashMap<>();
        raw.put("use_volume_filter", false);
        assertThat(strategy.evaluate(w, StrategyParams.of(strategy.paramsSchema(), raw)).hit())
                .isTrue();
    }

    @Test
    void requireGoldenToggleSkipsCrossCondition() {
        StrategyWindow flat = jumpWindow(1.6, 10.0);
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_macd_golden", false);
        assertThat(strategy.evaluate(flat, StrategyParams.of(strategy.paramsSchema(), raw)).hit())
                .isTrue();
    }

    @Test
    void deadCrossExits() {
        // 长涨后单日暴跌：dif 下穿 dea → dead
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 30; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.0 + i * 0.2).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(30)).close(8.0).build());
        StrategySignal s = strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy));
        assertThat(s.exit()).isTrue();
    }
}
