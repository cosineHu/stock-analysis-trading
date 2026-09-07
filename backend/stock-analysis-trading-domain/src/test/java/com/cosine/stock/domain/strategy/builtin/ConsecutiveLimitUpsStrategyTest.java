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
 * 连板股真假分支（票 M2-06 AC2；语义 = builtin/consecutive_limit_ups.py）。
 */
class ConsecutiveLimitUpsStrategyTest {

    private static final String SYM = "600000.SH";
    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final ConsecutiveLimitUpsStrategy strategy = new ConsecutiveLimitUpsStrategy();

    @Test
    void limitUpWithBoardsHits() {
        StrategyWindow w = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).consec(1, 0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).consec(2, 0).build()));
        StrategySignal s = strategy.evaluate(w, TestBars.defaults(strategy));
        assertThat(s.hit()).isTrue();
        assertThat(s.exit()).isFalse();
    }

    @Test
    void belowMinBoardsNoHit() {
        StrategyWindow w = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).consec(1, 0).build(),
                TestBars.bar(SYM, D0.plusDays(1)).consec(0, 0).build()));
        assertThat(strategy.evaluate(w, TestBars.defaults(strategy)).hit()).isFalse();
    }

    @Test
    void minBoardsParamAndLimitToggle() {
        StrategyWindow w = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).consec(1, 0).build()));
        // min_boards=1 + 当日连板 1 → 命中
        Map<String, Object> loose = new HashMap<>();
        loose.put("min_boards", 1);
        assertThat(strategy.evaluate(w, StrategyParams.of(strategy.paramsSchema(), loose)).hit())
                .isTrue();
        // 关闭连板数过滤：无连板但计数 ≥1 不成立…… 关闭后仅剩涨停锁板条件
        Map<String, Object> noBoards = new HashMap<>();
        noBoards.put("use_boards_filter", false);
        StrategyWindow oneBoard = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).consec(1, 0).build()));
        assertThat(strategy.evaluate(oneBoard, StrategyParams.of(strategy.paramsSchema(), noBoards)).hit())
                .isTrue();
        StrategyWindow none = TestBars.window(SYM, List.of(
                TestBars.bar(SYM, D0).consec(0, 0).build()));
        assertThat(strategy.evaluate(none, StrategyParams.of(strategy.paramsSchema(), noBoards)).hit())
                .isFalse();
    }
}
