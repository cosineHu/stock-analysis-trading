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
 * 均线粘合突破真假分支（票 M2-06 AC2；语义 = builtin/ma_convergence_breakout.py）。
 */
class MaConvergenceBreakoutStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final MaConvergenceBreakoutStrategy strategy = new MaConvergenceBreakoutStrategy();

    /**
     * historyBars 根粘合历史（带宽 = historySpreadPct%）+ 今日 bar（三线/收盘/量比/
     * 涨幅可调）。今日三线 ma5/10/20 = todayMa5/10.0/10.0。
     */
    private StrategyWindow window(double todayClose, double todayMa5, double historySpreadPct,
                                  Double volRatio, Double changePct, int historyBars) {
        double half = 10.0 * historySpreadPct / 200.0;
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < historyBars; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.0)
                    .trend(10.0, 10.0 + half, 10.0 - half, 10.0, 1.0, 0.0).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(historyBars)).close(todayClose)
                .trend(todayMa5, 10.0, 10.0, 10.0, volRatio, changePct).build());
        return TestBars.window(SYM, bars);
    }

    @Test
    void squeezeThenVolumeBreakoutHits() {
        StrategyWindow w = window(10.5, 10.15, 1.0, 1.3, 0.03, 25);
        StrategySignal s = strategy.evaluate(w, TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void wideBandHistoryBlocks() {
        // 近 5 日带宽 4% > 2.5% → squeeze 不成立
        StrategyWindow w = window(10.5, 10.15, 4.0, 1.3, 0.03, 25);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void noCloseBreakoutOrWeakChangeBlocks() {
        StrategyWindow inside = window(10.1, 10.15, 1.0, 1.3, 0.03, 25);
        assertThat(strategy.evaluate(inside, TestBars.defaults(strategy)).hit()).isFalse();
        StrategyWindow weakChange = window(10.5, 10.15, 1.0, 1.3, 0.01, 25);
        assertThat(strategy.evaluate(weakChange, TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void insufficientHistoryFailsClosed() {
        // 历史与今日 ma20 缺失（窗口不足的真实形态）→ tight 恒假 → squeeze 恒假
        double half = 0.05;
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i < 9; i++) {
            bars.add(TestBars.bar(SYM, D0.plusDays(i)).close(10.0)
                    .trend(10.0, 10.0 + half, null, 10.0, 1.0, 0.0).build());
        }
        bars.add(TestBars.bar(SYM, D0.plusDays(9)).close(10.5)
                .trend(10.15, 10.0, null, 10.0, 1.3, 0.03).build());
        assertThat(strategy.evaluate(TestBars.window(SYM, bars), TestBars.defaults(strategy)).hit())
                .isFalse();
    }

    @Test
    void belowMa10Exits() {
        StrategyWindow w = window(9.5, 10.15, 1.0, 1.3, 0.03, 25);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).exit()).isTrue();
    }

    @Test
    void volumeToggle() {
        StrategyWindow w = window(10.5, 10.15, 1.0, 1.0, 0.03, 25);
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_volume", false);
        assertThat(strategy.evaluate(w, StrategyParams.of(strategy.paramsSchema(), raw)).hit())
                .isTrue();
    }
}
