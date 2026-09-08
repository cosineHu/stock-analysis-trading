package com.cosine.stock.app.backtest;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回测任务注册表单元证据（票 M4-03）：job key 全参数摘要（user 维度前置）、
 * 创建者单次性、cancel 置中断位幂等、跨用户 cancel 拒绝、并发运行计数。
 */
class BacktestJobRegistryTest {

    private static String key(String user, String payload) {
        return BacktestJobRegistry.jobKey(user, payload);
    }

    @Test
    void jobKeyBindsUserDimension() {
        // 同参数不同用户 → 不同 key（跨用户取结果/cancel 天然拒绝的根机制）
        String alice = key("alice", "strategy_id=ma_golden_cross|matching=open_t+1");
        String carl = key("carl", "strategy_id=ma_golden_cross|matching=open_t+1");
        assertThat(alice).isNotEqualTo(carl);
        assertThat(alice).hasSize(12);   // md5 前 12 hex（TSP 同长）
        assertThat(key("alice", "strategy_id=ma_golden_cross|matching=open_t+1"))
                .isEqualTo(alice);       // 同参同用户 → 同 key（断线重连凭据）
    }

    @Test
    void getOrCreateReturnsCreatorExactlyOnce() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        String k = key("alice", "p1");
        BacktestJobRegistry.Entry first = registry.getOrCreateEntry(k, "alice");
        assertThat(first.created()).isTrue();
        BacktestJobRegistry.Entry second = registry.getOrCreateEntry(k, "alice");
        assertThat(second.created()).isFalse();
        assertThat(second.job()).isSameAs(first.job());
    }

    @Test
    void cancelSetsInterruptFlagIdempotently() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobRegistry.Job job = registry.getOrCreateEntry(key("alice", "p2"), "alice").job();
        assertThat(registry.cancel(key("alice", "p2"), "alice")).isTrue();
        assertThat(job.cancelled()).isTrue();
        // 幂等：已置位后 cancel 回 false（任务已被请求终止）
        assertThat(registry.cancel(key("alice", "p2"), "alice")).isFalse();
    }

    @Test
    void cancelCrossUserIsRejected() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        registry.getOrCreateEntry(key("alice", "p3"), "alice");
        // carl 的同参 key 含 carl 维度 → 查无此任务；即便直呼 alice 的 key 也按属主拒绝
        assertThat(registry.cancel(key("carl", "p3"), "carl")).isFalse();
        assertThat(registry.cancel(key("alice", "p3"), "carl")).isFalse();
    }

    @Test
    void cancelDoneJobIsRejected() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobRegistry.Job job = registry.getOrCreateEntry(key("alice", "p4"), "alice").job();
        job.complete(Map.of("stats", Map.of()), null);
        assertThat(job.done()).isTrue();
        assertThat(registry.cancel(key("alice", "p4"), "alice")).isFalse();
    }

    @Test
    void runningCounterPerUser() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        registry.getOrCreateEntry(key("alice", "p5"), "alice");
        registry.getOrCreateEntry(key("alice", "p6"), "alice");
        registry.getOrCreateEntry(key("carl", "p7"), "carl").job()
                .complete(null, "回测已取消");
        assertThat(registry.runningOf("alice")).isEqualTo(2);
        assertThat(registry.runningOf("carl")).isEqualTo(0); // 终态不计运行
    }

    @Test
    void progressHistoryAndTerminalStateRetention() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobRegistry.Job job = registry.getOrCreateEntry(key("alice", "p8"), "alice").job();
        job.addProgress(new BacktestJobRegistry.Progress(1, 40, "2025-06-02", 1_000_000.0));
        job.addProgress(new BacktestJobRegistry.Progress(21, 40, "2025-07-02", 1_010_000.0));
        assertThat(job.progressSnapshot()).extracting(BacktestJobRegistry.Progress::day)
                .containsExactly(1, 21);
        Map<String, Object> payload = Map.of("stats", Map.of("n_trades", 1));
        job.complete(payload, null);
        assertThat(job.done()).isTrue();
        assertThat(job.error()).isNull();
        assertThat(job.result()).isSameAs(payload);
        // 终态后 progress 历史留存（断线重连回放语义）
        assertThat(job.progressSnapshot()).hasSize(2);
    }

    @Test
    void cancelledJobTerminalErrorIsRecorded() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobRegistry.Job job = registry.getOrCreateEntry(key("alice", "p9"), "alice").job();
        job.cancel();
        // 引擎侧退出后编排发布「回测已取消」终态（BacktestJobExe.runJob 契约）
        job.complete(null, "回测已取消");
        assertThat(job.done()).isTrue();
        assertThat(job.error()).isEqualTo("回测已取消");
    }
}
