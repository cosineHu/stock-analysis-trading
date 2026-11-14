package com.cosine.stock.app.ai.assistant;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 动作确认闸门（TSP {@code actions.py} 对偶）。
 *
 * <p>回归意义：三态必须分开——把「超时没人点」回成「用户拒绝」会让模型误以为
 * 用户明确反对该操作，进而放弃合理路径。另锁容量上限与清扫，防注册表无界增长。
 */
final class PendingActionsTest {

    @Test
    void approveResolvesApproved() {
        PendingActions actions = new PendingActions();
        PendingActions.Pending pending = actions.register("c1", "add_to_watchlist", Map.of());
        assertThat(actions.resolve("c1", true)).isEqualTo(PendingActions.APPROVED);
        assertThat(actions.await(pending)).isEqualTo(PendingActions.APPROVED);
    }

    @Test
    void denyResolvesDenied() {
        PendingActions actions = new PendingActions();
        PendingActions.Pending pending = actions.register("c1", "add_to_watchlist", Map.of());
        assertThat(actions.resolve("c1", false)).isEqualTo(PendingActions.DENIED);
        assertThat(actions.await(pending)).isEqualTo(PendingActions.DENIED);
        assertThat(PendingActions.DENIED).as("拒绝不等于超时").isNotEqualTo(PendingActions.EXPIRED);
    }

    @Test
    void resolveUnknownReturnsNull() {
        PendingActions actions = new PendingActions();
        assertThat(actions.resolve("ghost", true)).isNull();
    }

    @Test
    void resolveTwiceSecondReturnsNull() {
        PendingActions actions = new PendingActions();
        actions.register("c1", "add_to_watchlist", Map.of());
        assertThat(actions.resolve("c1", true)).isEqualTo(PendingActions.APPROVED);
        assertThat(actions.resolve("c1", true)).as("条目已消费").isNull();
    }

    @Test
    void timeoutYieldsExpiredAndRemovesEntry() {
        // 0 秒超时 + 假时钟：不真等 120 秒
        AtomicLong clock = new AtomicLong(0);
        PendingActions actions = new PendingActions(0, clock::get);
        PendingActions.Pending pending = actions.register("c1", "run_backtest", Map.of());
        assertThat(actions.size()).isEqualTo(1);
        assertThat(actions.await(pending)).isEqualTo(PendingActions.EXPIRED);
        assertThat(actions.size()).as("超时后条目应摘除").isZero();
    }

    @Test
    void overflowDropsOldestAsExpired() {
        PendingActions actions = new PendingActions();
        PendingActions.Pending first = actions.register("c0", "sync_data", Map.of());
        for (int i = 1; i <= PendingActions.MAX_PENDING; i++) {
            actions.register("c" + i, "sync_data", Map.of());
        }
        assertThat(actions.size()).isEqualTo(PendingActions.MAX_PENDING);
        assertThat(actions.await(first)).as("最旧条目溢出后按 expired 处理").isEqualTo(PendingActions.EXPIRED);
    }

    @Test
    void sweepRemovesLongStaleEntriesOnRegister() {
        AtomicLong clock = new AtomicLong(0);
        PendingActions actions = new PendingActions(120, clock::get);
        actions.register("old", "sync_data", Map.of());
        // 越过 timeout + 60s 的清扫阈值
        clock.set(TimeUnit.SECONDS.toNanos(200));
        actions.register("fresh", "sync_data", Map.of());
        assertThat(actions.names()).containsKey("fresh").doesNotContainKey("old");
    }

    @Test
    void argsAreCopiedDefensively() {
        PendingActions actions = new PendingActions();
        HashMap<String, Object> mutable = new HashMap<>(Map.of("symbol", "600519.SH"));
        PendingActions.Pending pending = actions.register("c1", "add_to_watchlist", mutable);
        mutable.put("symbol", "000001.SZ");
        assertThat(pending.args()).containsEntry("symbol", "600519.SH");
    }

    @Test
    void defaultTimeoutMatchesUpstream120s() {
        assertThat(new PendingActions().timeoutSeconds()).isEqualTo(120);
    }
}
