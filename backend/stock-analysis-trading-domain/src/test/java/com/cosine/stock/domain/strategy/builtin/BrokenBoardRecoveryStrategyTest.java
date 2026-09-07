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
 * 断板反包真假分支（票 M2-06 AC2；语义 = builtin/broken_board_recovery.py）。
 */
class BrokenBoardRecoveryStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final BrokenBoardRecoveryStrategy strategy = new BrokenBoardRecoveryStrategy();

    private StrategyWindow window(boolean locked, Double volRatio, Double changePct) {
        return TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(10).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(10.4).ma20(10.0)
                        .consec(locked ? 1 : 0, 0)
                        .volRatio5d(volRatio).changePct(changePct)
                        .build()));
    }

    @Test
    void limitUpWithVolumeAndChangeHits() {
        assertThat(strategy.evaluate(window(true, 1.6, 0.04), TestBars.defaults(strategy)).hit())
                .isTrue();
    }

    @Test
    void eachGateBlocksWhenOn() {
        assertThat(strategy.evaluate(window(false, 1.6, 0.04), TestBars.defaults(strategy)).hit())
                .isFalse();   // 未涨停
        assertThat(strategy.evaluate(window(true, 1.2, 0.04), TestBars.defaults(strategy)).hit())
                .isFalse();   // 量比不足
        assertThat(strategy.evaluate(window(true, 1.6, 0.02), TestBars.defaults(strategy)).hit())
                .isFalse();   // 涨幅不足（阈值 0.03 小数）
    }

    @Test
    void togglesRestoreHits() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("require_limit_up", false);
        assertThat(strategy.evaluate(window(false, 1.6, 0.04),
                StrategyParams.of(strategy.paramsSchema(), raw)).hit()).isTrue();

        Map<String, Object> noChange = new HashMap<>();
        noChange.put("use_change_filter", false);
        assertThat(strategy.evaluate(window(true, 1.6, 0.02),
                StrategyParams.of(strategy.paramsSchema(), noChange)).hit()).isTrue();
    }

    @Test
    void ma20BreakdownCrossExits() {
        StrategyWindow w = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).close(10.5).ma20(10.0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).close(9.5).ma20(10.0).build()));
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).exit()).isTrue();
    }
}
