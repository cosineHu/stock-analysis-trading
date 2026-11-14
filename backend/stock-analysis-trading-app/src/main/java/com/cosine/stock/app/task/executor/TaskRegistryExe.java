package com.cosine.stock.app.task.executor;

import com.alibaba.cola.exception.BizException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

/**
 * 进行中任务注册表（TSP {@code app/api/task_registry.py} 对偶）。
 *
 * <p><b>解决的问题</b>：回测/挖掘/walk-forward/稳健优化都是长任务，运行 id 只存在
 * 发起页的 localStorage 里，换个标签页或换设备就接不回来了。注册表把「当前有什么
 * 任务在跑」放到服务端，页面挂载时读一次即可接回。
 *
 * <p><b>为什么是内存态而不是数据库</b>：上游就是进程内字典。这张表是「当前正在跑的
 * 东西」的快照，进程重启后那些任务本来也就不跑了——持久化它们反而会让用户看到一批
 * 永远 running 的幽灵任务。因此这里明确<b>不落库</b>，并带 TTL 回收。
 *
 * <p><b>失败必须静默</b>：前端 {@code taskRegistry.ts} 的上报是 fire-and-forget
 * 且 catch 全部错误（注释：「注册表缺失/旧后端/网络断 → 功能自动退化为原来的单机
 * localStorage 行为，绝不阻塞或打断任务本身」）。所以本类的方法不允许抛异常打断调用方。
 *
 * <p><b>幂等</b>：id 由前端按 {@code kind + djb2(payload)} 生成，同一任务的
 * running → done 两次上报落到同一条记录上（覆盖更新）。
 */
@Component
public class TaskRegistryExe {

    /** 单条任务存活上限：超过即视为幽灵（页面早已关闭，终态上报丢了）。 */
    static final long TTL_MILLIS = 12 * 60 * 60 * 1000L;
    /** 全局条数上限（防内存无界增长；超限丢最旧的已终态任务）。 */
    static final int MAX_ENTRIES = 200;

    private final Map<String, Map<String, Object>> tasks = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public TaskRegistryExe() {
        this(System::currentTimeMillis);
    }

    /** 测试注入时钟。 */
    TaskRegistryExe(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * 上报一次任务状态（上游 PUT {@code /api/task-registry/{id}}）。
     *
     * @param id      前端生成的 {@code kind:fingerprint}
     * @param kind    任务种类（backtest / mining / walkforward / robust_optimizer）
     * @param status  running / done / error
     * @param label   展示名（可为空）
     * @param payload 任务参数快照（接回时用来重建请求）
     */
    public Map<String, Object> upsert(String id, String kind, String status,
                                      String label, Map<String, Object> payload) {
        long now = clock.getAsLong();
        sweep(now);

        Map<String, Object> existing = tasks.get(id);
        long startedAt = existing != null
                ? ((Number) existing.getOrDefault("started_at", now)).longValue()
                : now;
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", id);
        record.put("kind", kind);
        record.put("label", label == null ? "" : label);
        record.put("payload", payload == null ? Map.of() : payload);
        record.put("status", status);
        record.put("started_at", startedAt);
        record.put("updated_at", now);
        tasks.put(id, record);

        if (tasks.size() > MAX_ENTRIES) {
            evictOldestFinished();
        }
        return record;
    }

    /**
     * 列出任务（上游 GET {@code /api/task-registry?kind=}），按 {@code updated_at} 倒序。
     * 前端 {@code fetchRunningTask} 依赖「倒序 + 取第一条 running」。
     */
    public Map<String, Object> list(String kind) {
        sweep(clock.getAsLong());
        List<Map<String, Object>> items = new ArrayList<>(tasks.values());
        if (kind != null && !kind.isBlank()) {
            items = items.stream()
                    .filter(t -> kind.equals(t.get("kind")))
                    .collect(Collectors.toCollection(ArrayList::new));
        }
        items.sort(Comparator.comparingLong(
                (Map<String, Object> t) -> ((Number) t.getOrDefault("updated_at", 0L)).longValue())
                .reversed());
        return Map.of("items", List.copyOf(items));
    }

    /** 单条读取；不存在 → 404（调用方转语义错误）。 */
    public Map<String, Object> get(String id) {
        sweep(clock.getAsLong());
        Map<String, Object> record = tasks.get(id);
        if (record == null) {
            throw new BizException("TASK-404", "任务记录不存在: " + id);
        }
        return record;
    }

    /** 删除一条（终态任务清理）。 */
    public Map<String, Object> delete(String id) {
        return Map.of("deleted", tasks.remove(id) != null);
    }

    private void sweep(long now) {
        tasks.entrySet().removeIf(e ->
                now - ((Number) e.getValue().getOrDefault("updated_at", now)).longValue() > TTL_MILLIS);
    }

    /** 超限时优先丢已终态的旧记录（running 任务即便很老也保留，用户可能还在等）。 */
    private void evictOldestFinished() {
        tasks.values().stream()
                .filter(t -> !"running".equals(t.get("status")))
                .min(Comparator.comparingLong(
                        (Map<String, Object> t) -> ((Number) t.getOrDefault("updated_at", 0L)).longValue()))
                .map(t -> (String) t.get("id"))
                .ifPresent(tasks::remove);
    }
}
