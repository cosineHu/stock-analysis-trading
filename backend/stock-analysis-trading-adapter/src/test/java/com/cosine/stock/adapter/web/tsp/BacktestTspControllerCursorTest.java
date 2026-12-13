package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.backtest.BacktestEvidenceExe;
import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.backtest.BacktestJobRegistry;
import com.cosine.stock.app.backtest.BacktestMarketView;
import com.cosine.stock.app.backtest.BacktestQuotaService;
import com.cosine.stock.app.backtest.BacktestRequests;
import com.cosine.stock.app.backtest.BacktestRunsExe;
import com.cosine.stock.app.backtest.StrategyOptimizeExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

final class BacktestTspControllerCursorTest {

    private static final String USER = "cursor-user";

    @Test
    void missingCursorStartsAtZeroAndDecimalCursorIsAccepted() {
        assertThat(BacktestTspController.parseLastEventId(null)).isZero();
        assertThat(BacktestTspController.parseLastEventId("0")).isZero();
        assertThat(BacktestTspController.parseLastEventId("123456")).isEqualTo(123456L);
    }

    @Test
    void negativeSignedWhitespaceAndOverflowCursorsAreRejected() {
        for (String cursor : new String[] {"-1", "+1", " 1", "1 ", "1.0", "9223372036854775808"}) {
            assertThatThrownBy(() -> BacktestTspController.parseLastEventId(cursor))
                    .isInstanceOf(BizException.class);
        }
    }

    @Test
    void cursorPastKnownProgressIsRejectedBeforeStreamLaunch() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobExe jobExe = mock(BacktestJobExe.class);
        BacktestTspController controller = controller(jobExe, registry);
        try {
            BacktestJobRegistry.Job job = runningJob(registry);
            addProgress(job);

            assertThatThrownBy(() -> controller.strategyStream(query(), "2"))
                    .isInstanceOf(BizException.class);
            verify(jobExe, never()).launchStrategy(any(), eq(false));
        } finally {
            controller.shutdown();
            registry.shutdown();
        }
    }

    @Test
    void cursorPastTerminalIsRejectedBeforeStreamLaunch() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobExe jobExe = mock(BacktestJobExe.class);
        BacktestTspController controller = controller(jobExe, registry);
        try {
            BacktestJobRegistry.Job job = runningJob(registry);
            addProgress(job);
            ReflectionTestUtils.invokeMethod(job, "complete", Map.of("result", true), null);

            assertThatThrownBy(() -> controller.strategyStream(query(), "3"))
                    .isInstanceOf(BizException.class);
            verify(jobExe, never()).launchStrategy(any(), eq(false));
        } finally {
            controller.shutdown();
            registry.shutdown();
        }
    }

    @Test
    void inRangeProgressCursorIsAccepted() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobExe jobExe = mock(BacktestJobExe.class);
        BacktestTspController controller = controller(jobExe, registry);
        try {
            BacktestJobRegistry.Job job = runningJob(registry);
            addProgress(job);
            when(jobExe.launchStrategy(any(BacktestRequests.StrategyParams.class), eq(false)))
                    .thenReturn(new BacktestJobExe.Launch(job, false));

            assertThat(controller.strategyStream(query(), "1")).isInstanceOf(SseEmitter.class);
            verify(jobExe).launchStrategy(any(BacktestRequests.StrategyParams.class), eq(false));
        } finally {
            controller.shutdown();
            registry.shutdown();
        }
    }

    @Test
    void consumedTerminalCursorCompletesWithoutReplayingTerminalEvent() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestTspController controller = controller(mock(BacktestJobExe.class), registry);
        try {
            BacktestJobRegistry.Job job = runningJob(registry);
            addProgress(job);
            ReflectionTestUtils.invokeMethod(job, "complete", Map.of("result", true), null);
            RecordingEmitter emitter = new RecordingEmitter();

            ReflectionTestUtils.invokeMethod(controller, "pump", emitter, job, 2L);

            assertThat(emitter.sendCount).isEqualTo(1); // connection comment only; no terminal frame
            assertThat(emitter.completed).isTrue();
        } finally {
            controller.shutdown();
            registry.shutdown();
        }
    }

    private static BacktestTspController controller(BacktestJobExe jobExe,
                                                     BacktestJobRegistry registry) {
        UserContextResolver users = mock(UserContextResolver.class);
        when(users.currentUsername()).thenReturn(USER);
        return new BacktestTspController(jobExe, registry,
                mock(BacktestMarketView.class), mock(BacktestQuotaService.class), users,
                mock(BacktestEvidenceExe.class), mock(StrategyOptimizeExe.class),
                mock(BacktestRunsExe.class));
    }

    private static BacktestJobRegistry.Job runningJob(BacktestJobRegistry registry) {
        BacktestRequests.StrategyParams params = BacktestRequests.fromQuery(query());
        String key = BacktestJobRegistry.jobKey(USER, BacktestRequests.canonicalKeyPayload(params));
        return registry.getOrCreateEntry(key, USER).job();
    }

    private static Map<String, String> query() {
        return Map.of("strategy_id", "cursor-fixture");
    }

    private static void addProgress(BacktestJobRegistry.Job job) {
        ReflectionTestUtils.invokeMethod(job, "addProgress",
                new BacktestJobRegistry.Progress(1, 1, "2026-12-11", 100_000.0));
    }

    private static final class RecordingEmitter extends SseEmitter {
        private int sendCount;
        private boolean completed;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            sendCount++;
        }

        @Override
        public void complete() {
            completed = true;
        }
    }
}
