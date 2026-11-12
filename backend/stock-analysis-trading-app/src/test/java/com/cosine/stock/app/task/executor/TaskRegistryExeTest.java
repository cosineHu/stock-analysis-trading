package com.cosine.stock.app.task.executor;

import com.alibaba.cola.exception.BizException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 任务注册表（上游 {@code task_registry.py} 对偶）。
 *
 * <p>核心契约三条：幂等覆盖（running→done 同一条）、倒序（前端取首条 running）、
 * TTL 回收（不落库，进程重启即空是设计而非缺陷）。
 */
final class TaskRegistryExeTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final TaskRegistryExe exe = new TaskRegistryExe(now::get);

    @Test
    void upsertIsIdempotentOnSameId() {
        exe.upsert("backtest:abc", "backtest", "running", "回测 A", Map.of("symbol", "600000.SH"));
        now.addAndGet(1000);
        exe.upsert("backtest:abc", "backtest", "done", "回测 A", Map.of("symbol", "600000.SH"));

        var items = items(exe.list("backtest"));
        assertThat(items).as("同一 id 只应有一条记录").hasSize(1);
        assertThat(items.get(0).get("status")).isEqualTo("done");
        assertThat(items.get(0).get("started_at")).as("started_at 不被终态上报刷新")
                .isEqualTo(1_000_000L);
    }

    @Test
    void listIsNewestFirstSoFrontendPicksActiveTask() {
        exe.upsert("backtest:1", "backtest", "running", "旧", Map.of());
        now.addAndGet(1000);
        exe.upsert("backtest:2", "backtest", "running", "新", Map.of());

        var items = items(exe.list(null));
        assertThat(items.get(0).get("id")).as("倒序：最新更新在前").isEqualTo("backtest:2");
    }

    @Test
    void listFiltersByKind() {
        exe.upsert("backtest:1", "backtest", "running", "", Map.of());
        exe.upsert("mining:1", "mining", "running", "", Map.of());
        assertThat(items(exe.list("mining"))).hasSize(1);
        assertThat(items(exe.list("mining")).get(0).get("kind")).isEqualTo("mining");
        assertThat(items(exe.list(null))).hasSize(2);
    }

    @Test
    void expiredEntriesAreSweptNotServed() {
        exe.upsert("backtest:old", "backtest", "running", "老任务", Map.of());
        // 超过 TTL：页面早已关闭、终态上报丢了 → 当幽灵任务丢弃
        now.addAndGet(TaskRegistryExe.TTL_MILLIS + 1);
        assertThat(items(exe.list(null))).as("过期条目不得出现在列表里").isEmpty();
    }

    @Test
    void unknownIdIs404NotSilentNull() {
        assertThatThrownBy(() -> exe.get("nope"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrCode())
                .isEqualTo("TASK-404");
    }

    @Test
    void deleteIsIdempotent() {
        exe.upsert("backtest:x", "backtest", "done", "", Map.of());
        assertThat(exe.delete("backtest:x")).containsEntry("deleted", true);
        assertThat(exe.delete("backtest:x")).as("重复删也算成功（前端不关心）")
                .containsEntry("deleted", false);
    }

    @Test
    void evictionDropsFinishedBeforeRunning() {
        // 灌满上限：一半 running 一半 done
        for (int i = 0; i < TaskRegistryExe.MAX_ENTRIES; i++) {
            now.addAndGet(1);
            exe.upsert("t:" + i, "backtest", i % 2 == 0 ? "running" : "done", "", Map.of());
        }
        now.addAndGet(1);
        exe.upsert("t:new", "backtest", "running", "", Map.of());

        var items = items(exe.list(null));
        assertThat(items.size()).as("不得超上限").isLessThanOrEqualTo(TaskRegistryExe.MAX_ENTRIES);
        assertThat(items.stream().filter(t -> "running".equals(t.get("status"))).count())
                .as("淘汰优先丢已终态，running 保留").isGreaterThan(1);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> response) {
        return (List<Map<String, Object>>) response.get("items");
    }
}
