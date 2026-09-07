package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.TestBars;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 涨停基因活跃股真假分支（票 M2-06 AC2；语义 = builtin/active_limit_gene.py）。
 */
class ActiveLimitGeneStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final ActiveLimitGeneStrategy strategy = new ActiveLimitGeneStrategy();

    /** 61 根 bar：60 根历史（3 根触板）+ 今日休整 bar。 */
    private StrategyWindow window(double todayChange, double todayVolRatio) {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 60; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10)
                    .consec(i % 20 == 1 || i % 20 == 2 ? 1 : 0, 0).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(60)).close(10)
                .volRatio5d(todayVolRatio).changePct(todayChange).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void restingDayAfterLimitGeneHits() {
        StrategySignal s = strategy.evaluate(window(0.01, 1.0), TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void hotDayOrVolumeExpansionBlocks() {
        assertThat(strategy.evaluate(window(0.08, 1.0), TestBars.defaults(strategy)).hit())
                .isFalse();   // 涨幅 8% ≥ 7% 上限
        assertThat(strategy.evaluate(window(0.01, 1.3), TestBars.defaults(strategy)).hit())
                .isFalse();   // 量比 1.3 > 1.2 上限
    }

    @Test
    void insufficientLimitCountBlocks() {
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 60; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10).consec(0, 0).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(60)).close(10)
                .volRatio5d(1.0).changePct(0.01).build());
        assertThat(strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy)).hit())
                .isFalse();
    }

    @Test
    void geneCooldownExits() {
        // 60 日涨停计数 1 < min_limit_count − 1 = 2 → 出场
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 60; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10)
                    .consec(i == 5 ? 1 : 0, 0).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(60)).close(10)
                .volRatio5d(1.0).changePct(0.01).build());
        StrategySignal s = strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy));
        assertThat(s.hit()).isFalse();
        assertThat(s.exit()).isTrue();
    }
}
