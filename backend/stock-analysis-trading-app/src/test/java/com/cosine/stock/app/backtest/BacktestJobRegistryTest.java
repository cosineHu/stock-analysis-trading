package com.cosine.stock.app.backtest;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    // ── B 组 #14（TSP _acquire_or_evict_job / _cleanup_stale_jobs / _finish_job 对偶） ── */

    @Test
    void forceRebuildDiscardsCompletedJob() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobRegistry.Entry first = registry.getOrCreateEntry("k1", "u");
        first.job().complete(Map.of("r", 1), null);
        assertThat(first.job().done()).isTrue();

        // 非 force：复用已完成任务（缓存回放语义）
        BacktestJobRegistry.Entry reuse = registry.getOrCreateEntry("k1", "u");
        assertThat(reuse.created()).isFalse();
        assertThat(reuse.job()).isSameAs(first.job());

        // force：已完成任务丢弃重建（新 job 对象，不回放旧结果）
        BacktestJobRegistry.Entry forced = registry.getOrCreateEntry("k1", "u", true);
        assertThat(forced.created()).isTrue();
        assertThat(forced.job()).isNotSameAs(first.job());
        assertThat(forced.job().done()).isFalse();
    }

    @Test
    void workBusyWhenActiveJobsReachCap() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        for (int i = 0; i < BacktestJobRegistry.MAX_ACTIVE_JOBS; i++) {
            registry.getOrCreateEntry("active-" + i, "u");
        }
        assertThatThrownBy(() -> registry.getOrCreateEntry("overflow", "u"))
                .isInstanceOf(BacktestJobRegistry.WorkBusyException.class)
                .hasMessageContaining("等待队列已满");
        // 完成一个后可再建（active 只计未完成）
        registry.find("active-0").complete(Map.of(), null);
        assertThat(registry.getOrCreateEntry("overflow", "u").created()).isTrue();
    }

    @Test
    void finishedJobsCappedByOldestEviction() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        for (int i = 0; i <= BacktestJobRegistry.MAX_FINISHED_JOBS; i++) {
            BacktestJobRegistry.Entry e = registry.getOrCreateEntry("fin" + i, "u");
            e.job().complete(Map.of("i", i), null);
        }
        // 完成 17 个 → 最旧的 1 个被淘汰，其余留存
        assertThat(registry.find("fin0")).isNull();
        assertThat(registry.find("fin1")).isNotNull();
        assertThat(registry.totalJobs()).isEqualTo(BacktestJobRegistry.MAX_FINISHED_JOBS);
    }

    @Test
    void generationStaleEvictsDoneJobsAndInvalidatesResult() {
        java.util.concurrent.atomic.AtomicReference<Map<String, String>> current =
                new java.util.concurrent.atomic.AtomicReference<>(Map.of(
                        "stock", "2026-07-20#36", "etf", "2026-07-20#36", "index", "2026-07-20#36"));
        BacktestJobRegistry registry = new BacktestJobRegistry(current::get);

        BacktestJobRegistry.Entry e = registry.getOrCreateEntry("gen1", "u");
        assertThat(e.job().revisions()).isEqualTo(current.get());

        // 数据世代前进后完成 → 结果作废置「日K数据已修正」（TSP _finish_job 同款）
        current.set(Map.of("stock", "2026-07-21#37", "etf", "2026-07-21#37",
                "index", "2026-07-21#37"));
        e.job().complete(Map.of("r", 1), null, registry.currentRevisions());
        assertThat(e.job().done()).isTrue();
        assertThat(e.job().result()).isNull();
        assertThat(e.job().error()).contains("日K数据已修正");

        // 世代失配的完成任务在懒清理中被逐出（不等 TTL）
        assertThat(registry.find("gen1")).isNull();

        // 同世代完成 → 结果保留
        BacktestJobRegistry.Entry e2 = registry.getOrCreateEntry("gen2", "u");
        e2.job().complete(Map.of("r", 2), null, registry.currentRevisions());
        assertThat(e2.job().result()).isNotNull();
        assertThat(registry.find("gen2")).isNotNull();
    }

    @Test
    void noRevisionSourceKeepsLegacyBehavior() {
        BacktestJobRegistry registry = new BacktestJobRegistry();
        BacktestJobRegistry.Entry e = registry.getOrCreateEntry("norev", "u");
        assertThat(e.job().revisions()).isEmpty();
        e.job().complete(Map.of("r", 1), null);
        assertThat(e.job().result()).isNotNull();
        assertThat(registry.find("norev")).isNotNull();
        assertThat(registry.currentRevisions()).isNull();
    }
}
