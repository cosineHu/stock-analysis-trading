package com.cosine.stock.app.guardian;

import com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票02 编排锚（无 Spring，仓储全桩）：注册→running→终态双写路径、取消竞态
 * 防回退、终态幂等首写胜、隔离谓词、全局单飞 409、异步执行失败落 failed。
 */
class GuardianRunOrchestrationTest {

    /** 仓储桩：全内存镜像最小查询面。 */
    static final class StubRepo extends GuardianRunIndexRepository {
        record Row(String runId, long userId, String status) {
        }

        final MapStub map = new MapStub();

        static final class MapStub {
            final java.util.concurrent.ConcurrentHashMap<String, String[]> rows =
                    new java.util.concurrent.ConcurrentHashMap<>();   // runId -> {userId, status}

            final java.util.concurrent.ConcurrentHashMap<String, String> signatures =
                    new java.util.concurrent.ConcurrentHashMap<>();
        }

        StubRepo() {
            super(null);
        }

        @Override
        public void insert(String runId, long userId, String source, String signature,
                           String requestJson) {
            map.rows.put(runId, new String[]{String.valueOf(userId), "queued"});
            map.signatures.put(signature, runId);
        }

        @Override
        public int updateStatus(long userId, String runId, String newStatus) {
            String[] row = map.rows.get(runId);
            if (row == null || !row[0].equals(String.valueOf(userId))) {
                return 0;
            }
            String current = row[1];
            boolean ok = switch (current) {
                case "queued" -> List.of("running", "cancelling", "failed", "cancelled",
                        "interrupted").contains(newStatus);
                case "running" -> List.of("succeeded", "failed", "cancelled",
                        "cancelling", "interrupted").contains(newStatus);
                case "cancelling" -> List.of("succeeded", "cancelled", "failed",
                        "interrupted").contains(newStatus);
                default -> false;
            };
            if (!ok) {
                throw new IllegalArgumentException("illegal transition " + current + "->" + newStatus);
            }
            row[1] = newStatus;
            return 1;
        }

        @Override
        public Optional<GuardianRunRow> findAnyActive() {
            return map.rows.entrySet().stream()
                    .filter(e -> List.of("queued", "running", "cancelling")
                            .contains(e.getValue()[1]))
                    .findFirst()
                    .map(e -> new GuardianRunRow(e.getKey(), Long.parseLong(e.getValue()[0]),
                            e.getValue()[1], "manual", "sig", "{}", null, Instant.now(), Instant.now()));
        }

        @Override
        public Optional<GuardianRunRow> findActiveBySignature(String signature) {
            String runId = map.signatures.get(signature);
            if (runId == null) {
                return Optional.empty();
            }
            return findAnyActive().filter(r -> r.runId().equals(runId));
        }

        @Override
        public boolean existsByRunId(String runId) {
            return map.rows.containsKey(runId);
        }

        @Override
        public int markAllInterrupted() {
            int n = 0;
            for (Map.Entry<String, String[]> e : map.rows.entrySet()) {
                if (List.of("queued", "running", "cancelling").contains(e.getValue()[1])) {
                    e.getValue()[1] = "interrupted";
                    n++;
                }
            }
            return n;
        }
    }

    private final StubRepo repo = new StubRepo();
    private final GuardianRunRegistry registry = new GuardianRunRegistry(repo);

    @Test
    void lifecycleQueuedRunningSucceededWithPgMirror() throws Exception {
        CountDownLatch executed = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        GuardianRunExe exe = new GuardianRunExe(registry, run -> {
            // 闸门：保证主线程能稳定观察 queued 中间态（虚拟线程可能在 submit
            // 返回前就跑完——CI 曾因此偶发 queued→succeeded 竞态红）。
            try {
                assertThat(gate.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            assertThat(run.status()).isEqualTo("running");
            registry.appendEvent(run, GuardianRunRegistry.GuardianRunEvents.PROGRESS,
                    Map.of("done", 1, "total", 1));
            executed.countDown();
        }, dataDir());
        var run = exe.submit(7L, Map.of(), "manual", null);
        assertThat(run.status()).isEqualTo("queued");
        gate.countDown();
        assertThat(executed.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 100 && !run.done(); i++) {
            Thread.sleep(20);
        }
        assertThat(run.done()).isTrue();
        assertThat(run.status()).isEqualTo("succeeded");
        assertThat(repo.map.rows.get(run.runId())[1]).isEqualTo("succeeded");
        // 事件回放：queued → running → progress → succeeded
        List<String> names = run.eventHistory().stream()
                .map(GuardianRunRegistry.RunEvent::name).toList();
        assertThat(names).containsExactly("queued", "running", "progress", "succeeded");
        assertThat(registry.eventsFrom(run, 2)).hasSize(2);
    }

    @Test
    void executorFailureLandsFailedWithError() throws Exception {
        GuardianRunExe exe = new GuardianRunExe(registry, run -> {
            throw new IllegalStateException("boom");
        }, dataDir());
        var run = exe.submit(7L, Map.of(), "manual", null);
        for (int i = 0; i < 100 && !run.done(); i++) {
            Thread.sleep(20);
        }
        assertThat(run.status()).isEqualTo("failed");
        assertThat(run.error()).contains("boom");
        assertThat(repo.map.rows.get(run.runId())[1]).isEqualTo("failed");
    }

    @Test
    void globalSingleFlightRejectsSecondSubmit() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        AtomicReference<GuardianRunRegistry.GuardianRun> first = new AtomicReference<>();
        GuardianRunExe exe = new GuardianRunExe(registry, run -> {
            try {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }, dataDir());
        first.set(exe.submit(7L, Map.of(), "manual", null));
        for (int i = 0; i < 100 && repo.map.rows.get(first.get().runId())[1].equals("queued"); i++) {
            Thread.sleep(20);
        }
        // 第二提交（任意用户）→ 409 单飞
        assertThatThrownBy(() -> exe.submit(8L, Map.of(), "manual", null))
                .isInstanceOf(com.alibaba.cola.exception.BizException.class)
                .hasMessageContaining("已有守护复验任务在运行");
        gate.countDown();
    }

    @Test
    void cancelPreventsRunningRegressionAndSetsFlag() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean sawCancel = new AtomicBoolean(false);
        GuardianRunExe exe = new GuardianRunExe(registry, run -> {
            started.countDown();
            // 策略边界轮询取消标志（票04 的协作取消检查点同款）
            for (int i = 0; i < 200 && !run.cancelRequested(); i++) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            sawCancel.set(run.cancelRequested());
            // 取消协作退出由执行体自身落 cancelled（submit 包装层不代判）
            registry.complete(run, GuardianRunIndexRepository.STATUS_CANCELLED, null, null);
        }, dataDir());
        var run = exe.submit(7L, Map.of(), "manual", null);
        started.await(5, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(registry.cancel(7L, run.runId())).isTrue();
        for (int i = 0; i < 100 && !run.done(); i++) {
            Thread.sleep(20);
        }
        assertThat(sawCancel.get()).isTrue();
        assertThat(run.status()).isEqualTo("cancelled");
        assertThat(repo.map.rows.get(run.runId())[1]).isEqualTo("cancelled");
        // 跨用户取消 false（不泄露存在性）；终态后取消 false
        var done = exe.submit(9L, Map.of(), "manual", null);
        for (int i = 0; i < 100 && !done.done(); i++) {
            Thread.sleep(20);
        }
        assertThat(registry.cancel(7L, done.runId())).isFalse();
    }

    @Test
    void isolationPredicateHidesOtherUsersRun() {
        GuardianRunRegistry.GuardianRun run = registry.register(7L, "r-iso", "manual",
                "sig-iso", "{}");
        assertThat(registry.find(8L, "r-iso")).isEmpty();
        assertThat(registry.find(7L, "r-iso")).isPresent();
        assertThat(registry.cancel(8L, "r-iso")).isFalse();
    }

    @Test
    void requestValidationIsFailClosed() {
        GuardianRunExe exe = new GuardianRunExe(registry, run -> { }, dataDir());
        assertThatThrownBy(() -> exe.validate(Map.of("mode", "nope")))
                .isInstanceOf(com.alibaba.cola.exception.BizException.class);
        assertThatThrownBy(() -> exe.validate(Map.of("strategy_ids", "not-a-list")))
                .isInstanceOf(com.alibaba.cola.exception.BizException.class);
        assertThatThrownBy(() -> exe.validate(Map.of("strategy_ids", List.of("../x"))))
                .isInstanceOf(com.alibaba.cola.exception.BizException.class);
        assertThatThrownBy(() -> exe.validate(Map.of("thresholds", Map.of("k_max", 9))))
                .isInstanceOf(com.alibaba.cola.exception.BizException.class);
        // 合法形状规整：mode 缺省 recheck，strategy_ids 归一字符串
        var clean = exe.validate(Map.of("strategy_ids", List.of("a.b-c")));
        assertThat(clean.get("mode")).isEqualTo("recheck");
        assertThat(clean.get("strategy_ids")).isEqualTo(List.of("a.b-c"));
    }

    private com.cosine.stock.infrastructure.config.DataProperties dataDir() {
        var props = new com.cosine.stock.infrastructure.config.DataProperties();
        props.setDir("./data");
        return props;
    }
}
