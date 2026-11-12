package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.task.executor.TaskRegistryExe;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 进行中任务注册表（TSP {@code app/api/task_registry.py} 对偶，4 端点）。
 *
 * <p>回测/挖掘/walk-forward/稳健优化这四个长任务的运行 id 原本只在前端
 * localStorage 里，换标签页或换设备就接不回来。这套端点把「当前在跑什么」放到服务端。
 *
 * <p><b>前端对失败完全静默</b>（{@code taskRegistry.ts} 的 fire-and-forget + catch），
 * 所以这里不需要任何「降级」花招：正常返回就行，出错前端自动退回单机行为。
 */
@RestController
@RequestMapping("/api/task-registry")
public class TaskRegistryTspController {

    private final TaskRegistryExe registry;

    public TaskRegistryTspController(TaskRegistryExe registry) {
        this.registry = registry;
    }

    /** GET /api/task-registry?kind=：按 updated_at 倒序列出（前端取首条 running 接回）。 */
    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String kind) {
        return registry.list(kind);
    }

    /** PUT /api/task-registry/{id}：上报状态（幂等，同一 id 覆盖更新）。 */
    @PutMapping("/{id}")
    public Map<String, Object> upsert(@PathVariable String id,
                                      @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> safe = body == null ? Map.of() : body;
        return registry.upsert(id,
                str(safe.get("kind")),
                str(safe.getOrDefault("status", "running")),
                str(safe.get("label")),
                payload(safe.get("payload")));
    }

    /** GET /api/task-registry/{id}：单条读取（不存在 404）。 */
    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return registry.get(id);
    }

    /** DELETE /api/task-registry/{id}：删除（终态清理；不存在也算成功）。 */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        return registry.delete(id);
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }
}
