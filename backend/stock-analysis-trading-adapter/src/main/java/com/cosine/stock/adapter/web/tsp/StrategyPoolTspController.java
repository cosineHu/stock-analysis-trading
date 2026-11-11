package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.screener.StrategyPoolExe;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 策略池 v2（TSP v0.3.35 api/strategy_pool.py 逐条对偶）：池成员 / 策略库分组与
 * 归档 / 档案库的读写胶水。
 *
 * <p>薄层：参数校验 → {@link StrategyPoolExe} → 快照。GET 时把引擎当前策略 ID
 * 同步进 meta（惰性登记加入时间），让「按加入时间排序」立即生效。池是界面状态，
 * 写操作不做策略引擎存在性校验（前端按策略列表 prune 失效 ID，与 v1 行为一致）。
 *
 * <p>鉴权走统一 Spring Security 会话链；状态按当前登录用户隔离（V36 per-user）。
 * <pre>
 * GET    /api/strategy-pool                                  → {revision,groups,pool,meta}
 * PUT    /api/strategy-pool/entries 体 {pool,only_if_empty,expected_revision} → 同上
 * POST   /api/strategy-pool/entries/{strategyId}            → 同上
 * DELETE /api/strategy-pool/entries/{strategyId}            → 同上（不在池 404）
 * POST   /api/strategy-pool/strategies/{strategyId}/archive|unarchive → 同上
 * DELETE /api/strategy-pool/strategies/{strategyId}/record  → 同上（无记录 404）
 * POST   /api/strategy-pool/strategies/{strategyId}/group 体 {group|null} → 同上
 * POST   /api/strategy-pool/groups 体 {name}                → 同上 + {group}
 * PUT    /api/strategy-pool/groups/reorder 体 {ordered_ids} → 同上
 * PUT    /api/strategy-pool/groups/{groupId} 体 {name}      → 同上（不存在 404）
 * DELETE /api/strategy-pool/groups/{groupId}                → 同上（不存在 404）
 * </pre>
 */
@RestController
@RequestMapping("/api/strategy-pool")
public class StrategyPoolTspController {

    private final StrategyPoolExe poolExe;
    private final StrategyRegistry registry;

    public StrategyPoolTspController(StrategyPoolExe poolExe, StrategyRegistry registry) {
        this.poolExe = poolExe;
        this.registry = registry;
    }

    /** 完整快照（惰性登记引擎策略 ID 的加入时间）。 */
    @GetMapping
    public Map<String, Object> getPool() {
        return snapshot(poolExe.snapshot(engineStrategyIds()));
    }

    /** 整体替换池（顺序即池顺序；迁移上载 only_if_empty；乐观锁 expected_revision）。 */
    @PutMapping("/entries")
    public Map<String, Object> putEntries(@RequestBody Map<String, Object> request) {
        List<String> pool = stringList(request == null ? null : request.get("pool"));
        boolean onlyIfEmpty = Boolean.TRUE.equals(
                request == null ? null : request.get("only_if_empty"));
        Long expectedRevision = longField(request, "expected_revision");
        return snapshot(poolExe.setPool(pool, onlyIfEmpty, expectedRevision));
    }

    /** 单个入池（幂等；已归档 400）。 */
    @PostMapping("/entries/{strategyId}")
    public Map<String, Object> addEntry(@PathVariable String strategyId) {
        return snapshot(poolExe.add(strategyId));
    }

    /** 移出池（不归档不删除，只退出扫描；不在池 404）。 */
    @DeleteMapping("/entries/{strategyId}")
    public Map<String, Object> removeEntry(@PathVariable String strategyId) {
        return snapshot(poolExe.remove(strategyId));
    }

    // ── 策略库元数据：归档 / 分组 ────────────────────────────

    /** 归档策略（库级，可逆）：移入档案库并移出池；不删除策略定义。 */
    @PostMapping("/strategies/{strategyId}/archive")
    public Map<String, Object> archive(@PathVariable String strategyId) {
        return snapshot(poolExe.archive(strategyId));
    }

    /** 恢复策略：回到策略库（不自动回池）；未归档/无记录 404。 */
    @PostMapping("/strategies/{strategyId}/unarchive")
    public Map<String, Object> unarchive(@PathVariable String strategyId) {
        return snapshot(poolExe.unarchive(strategyId));
    }

    /** 删除该策略的库级记录（清理档案库中已删除的策略；策略定义不受影响）。 */
    @DeleteMapping("/strategies/{strategyId}/record")
    public Map<String, Object> discardRecord(@PathVariable String strategyId) {
        return snapshot(poolExe.discardRecord(strategyId));
    }

    /** 设置策略的自定义分组（null = 未分组；分组不存在 400）。 */
    @PostMapping("/strategies/{strategyId}/group")
    public Map<String, Object> setStrategyGroup(@PathVariable String strategyId,
                                                @RequestBody Map<String, Object> request) {
        String group = stringField(request, "group");
        return snapshot(poolExe.setStrategyGroup(strategyId, group));
    }

    // ── 分组定义（删除分组只摘标签，不动策略） ────────────────

    /** 建分组（重名 400）；响应附带新建分组 {group}。 */
    @PostMapping("/groups")
    public Map<String, Object> createGroup(@RequestBody Map<String, Object> request) {
        StrategyPoolExe.StateWithGroup outcome =
                poolExe.createGroup(stringField(request, "name"));
        Map<String, Object> body = snapshot(outcome.state());
        Map<String, Object> group = new LinkedHashMap<>();
        group.put("id", outcome.group().id());
        group.put("name", outcome.group().name());
        body.put("group", group);
        return body;
    }

    /** 按 id 顺序重排分组（数组顺序即展示顺序；集合不一致 400）。 */
    @PutMapping("/groups/reorder")
    public Map<String, Object> reorderGroups(@RequestBody Map<String, Object> request) {
        return snapshot(poolExe.reorderGroups(
                stringList(request == null ? null : request.get("ordered_ids"))));
    }

    /** 重命名分组（其他组重名 400；不存在 404）。 */
    @PutMapping("/groups/{groupId}")
    public Map<String, Object> renameGroup(@PathVariable String groupId,
                                           @RequestBody Map<String, Object> request) {
        return snapshot(poolExe.renameGroup(groupId, stringField(request, "name")));
    }

    /** 删除分组定义；组内策略保留并转为未分组（不存在 404）。 */
    @DeleteMapping("/groups/{groupId}")
    public Map<String, Object> deleteGroup(@PathVariable String groupId) {
        return snapshot(poolExe.deleteGroup(groupId));
    }

    // ── 内部 ─────────────────────────────────────────────────

    /** 快照形状（api/strategy_pool.py _snapshot 同键：revision/groups/pool/meta）。 */
    private static Map<String, Object> snapshot(StrategyPoolExe.State state) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("revision", state.revision());
        List<Map<String, Object>> groups = new ArrayList<>();
        for (StrategyPoolExe.Group g : state.groups()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", g.id());
            item.put("name", g.name());
            groups.add(item);
        }
        body.put("groups", groups);
        body.put("pool", List.copyOf(state.pool()));
        Map<String, Object> meta = new LinkedHashMap<>();
        state.meta().forEach((sid, m) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("group", m.group());
            item.put("archived", m.archived());
            item.put("archived_at", m.archivedAt());
            item.put("added_at", m.addedAt());
            meta.put(sid, item);
        });
        body.put("meta", meta);
        return body;
    }

    /** 引擎当前策略 ID（注册表全量——上游 engine.list_strategies 不过滤 research_only；引擎面不可用退化为空）。 */
    private List<String> engineStrategyIds() {
        try {
            List<String> ids = new ArrayList<>();
            for (BuiltinStrategy strategy : registry.all()) {
                ids.add(strategy.id());
            }
            return ids;
        } catch (RuntimeException e) {
            return List.of();   // 引擎瞬时不可用不应拖垮池快照（上游同裁量）
        }
    }

    private static String stringField(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static Long longField(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (value instanceof Number n) {
            return n.longValue();
        }
        return null;
    }

    private static List<String> stringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    out.add(String.valueOf(item));
                }
            }
        }
        return out;
    }
}
