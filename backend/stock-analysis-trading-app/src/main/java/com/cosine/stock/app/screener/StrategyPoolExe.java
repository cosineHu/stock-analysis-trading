package com.cosine.stock.app.screener;

import com.cosine.stock.app.setting.executor.PreferenceWriteExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.StrategyPoolErrors;
import com.cosine.stock.infrastructure.storage.screener.StrategyPoolRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import org.springframework.stereotype.Component;

/**
 * 策略池与策略库元数据（TSP v0.3.35 services/strategy_pool.py 逐条回移）。
 *
 * <p><b>概念分工</b>：池（pool）= 参与扫描的策略 ID 有序列表，纯顺序语义不带属性；
 * 策略库元数据（meta）= 按策略 ID 的<b>库级</b>属性（自定义分组 / 归档标记 / 加入
 * 时间）——分组/归档属于「策略库里的这个策略」，与是否在池中无关。
 *
 * <p><b>归档语义</b>（与因子/信号一致，可逆、不删除策略定义）：归档 = meta.archived
 * + 移出池（过期策略不再参与扫描）；恢复 = 仅解除归档回库，<b>不自动回池</b>。
 *
 * <p><b>revision</b>：每次写 +1——前端 latestSnapshot 据此丢弃晚到的旧响应；
 * {@code setPool} 支持 {@code expected_revision} 乐观锁（多窗口并发写冲突 400）。
 *
 * <p><b>登记偏差</b>：上游写盘时同步 ui_prefs.strategy_pool 影子（降级回滚旧前端
 * 用）并支持 v1 文件/偏好种子迁移——影子自 v0.3.36 起同步维护（{@link
 * PreferenceWriteExe#shadowStrategyPool}）；v1 文件/偏好种子迁移本仓无历史，
 * 空池起步（vendor 前端 maybeUploadLegacy 会把 localStorage 旧池经 only_if_empty
 * 上载闭环）。本仓 per-user 入库（V36 单行 jsonb 三段），上游为单用户 JSON 文件。
 */
@Component
public class StrategyPoolExe {

    /** 分组名上限（上游 _MAX_GROUP_NAME_LENGTH）。 */
    public static final int MAX_GROUP_NAME_LENGTH = 24;
    /** 池条目上限（上游 _MAX_POOL）。 */
    public static final int MAX_POOL = 500;
    /** 库级记录上限（上游 _MAX_META——惰性登记的护栏）。 */
    public static final int MAX_META = 2000;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final StrategyPoolRepository repository;
    private final UserContextResolver userContext;
    private final PreferenceWriteExe preferenceWriteExe;

    public StrategyPoolExe(StrategyPoolRepository repository, UserContextResolver userContext,
                           PreferenceWriteExe preferenceWriteExe) {
        this.repository = repository;
        this.userContext = userContext;
        this.preferenceWriteExe = preferenceWriteExe;
    }

    /** 分组定义（有序；id = uuid hex，上游 uuid4().hex 同形态）。 */
    public record Group(String id, String name) {
    }

    /** 策略库元数据单条（库级属性，与池无关）。 */
    public record Meta(String group, boolean archived, String archivedAt, String addedAt) {
    }

    /** 完整状态（读写都以整体为单位；revision 随每次写 +1）。 */
    public record State(long revision, List<Group> groups, List<String> pool,
                        Map<String, Meta> meta) {
    }

    // ------------------------------------------------------------ 读面

    /**
     * 完整快照 + 惰性登记：把引擎当前策略 ID 集合登记进 meta（added_at = 首次见到）
     * ——让「按加入时间排序」对新策略立即生效；已登记记录不动（加入时间不漂移）。
     * 引擎面由调用方传入（策略注册表 id 全量；引擎不可用时传空集，不补登记）。
     */
    public State snapshot(Iterable<String> knownStrategyIds) {
        State state = load();
        boolean changed = false;
        for (String id : knownStrategyIds) {
            if (id == null || id.isBlank() || state.meta().containsKey(id)) {
                continue;
            }
            if (state.meta().size() >= MAX_META) {
                break;
            }
            state.meta().put(id, new Meta(null, false, null, now()));
            changed = true;
        }
        return changed ? write(state) : state;
    }

    /**
     * 策略库元数据视图（/api/strategies 附加 {@code library} 字段用）：
     * {sid: {group, archived, archived_at, added_at, group_name}}——group_name 为
     * 分组 id → 名称解析（分组被删后 meta.group 已归一为 null，不会悬空）。
     */
    public Map<String, Object> libraryMetadata() {
        State state = load();
        Map<String, String> names = new HashMap<>();
        for (Group g : state.groups()) {
            names.put(g.id(), g.name());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        state.meta().forEach((sid, m) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("group", m.group());
            entry.put("group_name", m.group() == null ? null : names.get(m.group()));
            entry.put("archived", m.archived());
            entry.put("archived_at", m.archivedAt());
            entry.put("added_at", m.addedAt());
            out.put(sid, entry);
        });
        return out;
    }

    // ------------------------------------------------------------ 池成员

    /**
     * 整体替换池（顺序即池顺序）；重复 ID 拒绝；<b>已归档策略拒绝入池</b>。
     * {@code only_if_empty}：迁移上载语义——池非空时静默保留现状（另一窗口的新
     * 选择不被覆盖）；{@code expectedRevision} 乐观锁（不等 → 400 冲突）。
     */
    public State setPool(List<String> ids, boolean onlyIfEmpty, Long expectedRevision) {
        return mutate(state -> {
            if (onlyIfEmpty && !state.pool().isEmpty()) {
                return false;   // 迁移期间另一窗口已填入，不覆盖
            }
            if (expectedRevision != null && state.revision() != expectedRevision) {
                throw StrategyPoolErrors.invalid("策略池已在其他窗口更新，请刷新后重试");
            }
            Set<String> seen = new LinkedHashSet<>();
            for (String sid : ids) {
                if (sid == null || sid.isBlank()) {
                    throw StrategyPoolErrors.invalid("非法策略 ID");
                }
                if (!seen.add(sid)) {
                    throw StrategyPoolErrors.invalid("策略池条目重复: " + sid);
                }
            }
            if (seen.size() > MAX_POOL) {
                throw StrategyPoolErrors.invalid("策略池条目过多（最多 " + MAX_POOL + " 条）");
            }
            List<String> blocked = new ArrayList<>();
            for (String sid : seen) {
                Meta m = state.meta().get(sid);
                if (m != null && m.archived()) {
                    blocked.add(sid);
                }
            }
            if (!blocked.isEmpty()) {
                throw StrategyPoolErrors.invalid("已归档策略不能入池，请先恢复: "
                        + String.join(", ", blocked));
            }
            state.pool().clear();
            state.pool().addAll(seen);
            return true;
        });
    }

    /** 单个入池（幂等：已在池 → 现状；已归档 → 400）。 */
    public State add(String strategyId) {
        return mutate(state -> {
            if (state.pool().contains(strategyId)) {
                return false;
            }
            Meta m = state.meta().get(strategyId);
            if (m != null && m.archived()) {
                throw StrategyPoolErrors.invalid("该策略已归档，请先在档案库恢复");
            }
            state.pool().add(strategyId);
            ensureMeta(state, strategyId);
            return true;
        });
    }

    /** 移出策略池（不归档不删除，只退出扫描）；不在池 → 404。 */
    public State remove(String strategyId) {
        return mutate(state -> {
            if (!state.pool().contains(strategyId)) {
                throw StrategyPoolErrors.notFound("该策略不在策略池中");
            }
            state.pool().removeIf(strategyId::equals);
            return true;
        });
    }

    // ------------------------------------------------------------ 库级元数据

    /** 归档：库级标记 + 移出池（可逆；不删除策略定义）。未登记过的策略先补登记。 */
    public State archive(String strategyId) {
        return mutate(state -> {
            Meta existing = ensureMeta(state, strategyId);
            state.meta().put(strategyId, new Meta(existing.group(), true, now(),
                    existing.addedAt()));
            state.pool().removeIf(strategyId::equals);
            return true;
        });
    }

    /** 恢复：解除归档回库，<b>不自动回池</b>；未归档/无记录 → 404。 */
    public State unarchive(String strategyId) {
        return mutate(state -> {
            Meta existing = state.meta().get(strategyId);
            if (existing == null || !existing.archived()) {
                throw StrategyPoolErrors.notFound("该策略不在档案库中");
            }
            state.meta().put(strategyId, new Meta(existing.group(), false, null,
                    existing.addedAt()));
            return true;
        });
    }

    /** 删除库级记录（档案库清理已删除策略用）；无记录 → 404。池内同步摘除。 */
    public State discardRecord(String strategyId) {
        return mutate(state -> {
            if (state.meta().remove(strategyId) == null) {
                throw StrategyPoolErrors.notFound("该策略没有库级记录");
            }
            state.pool().removeIf(strategyId::equals);
            return true;
        });
    }

    /** 设置策略自定义分组（null = 未分组）；分组不存在 → 400。 */
    public State setStrategyGroup(String strategyId, String groupId) {
        return mutate(state -> {
            requireGroupId(groupId, state.groups());
            Meta existing = ensureMeta(state, strategyId);
            state.meta().put(strategyId, new Meta(groupId, existing.archived(),
                    existing.archivedAt(), existing.addedAt()));
            return true;
        });
    }

    // ------------------------------------------------------------ 分组定义

    /** 建分组（名称 casefold 去重）；重名 → 400。返回 (状态, 新分组)。 */
    public StateWithGroup createGroup(String name) {
        String normalized = normalizeGroupName(name);
        State state = mutate(s -> {
            for (Group g : s.groups()) {
                if (g.name().toLowerCase().equalsIgnoreCase(normalized)) {
                    throw StrategyPoolErrors.invalid("分组名称已存在");
                }
            }
            s.groups().add(new Group(UUID.randomUUID().toString().replace("-", ""),
                    normalized));
            return true;
        });
        return new StateWithGroup(state, state.groups().get(state.groups().size() - 1));
    }

    /** 重命名分组（其他组重名 → 400；不存在 → 404）。 */
    public State renameGroup(String groupId, String name) {
        String normalized = normalizeGroupName(name);
        return mutate(state -> {
            Group target = findGroup(state, groupId);
            for (Group g : state.groups()) {
                if (!g.id().equals(groupId)
                        && g.name().toLowerCase().equalsIgnoreCase(normalized)) {
                    throw StrategyPoolErrors.invalid("分组名称已存在");
                }
            }
            state.groups().set(state.groups().indexOf(target),
                    new Group(target.id(), normalized));
            return true;
        });
    }

    /** 按 id 顺序重排分组（数组顺序即展示顺序）；集合不一致 → 400。 */
    public State reorderGroups(List<String> orderedIds) {
        return mutate(state -> {
            Map<String, Group> byId = new LinkedHashMap<>();
            for (Group g : state.groups()) {
                byId.put(g.id(), g);
            }
            Set<String> wanted = new LinkedHashSet<>(orderedIds);
            if (orderedIds.size() != byId.size() || !wanted.equals(byId.keySet())) {
                throw StrategyPoolErrors.invalid("分组顺序与现有分组不一致");
            }
            List<Group> reordered = new ArrayList<>();
            for (String id : orderedIds) {
                reordered.add(byId.get(id));
            }
            state.groups().clear();
            state.groups().addAll(reordered);
            return true;
        });
    }

    /** 删除分组定义；组内策略保留并转为未分组（仅摘标签）；不存在 → 404。 */
    public State deleteGroup(String groupId) {
        return mutate(state -> {
            if (state.groups().removeIf(g -> g.id().equals(groupId))) {
                state.meta().replaceAll((sid, m) -> groupId.equals(m.group())
                        ? new Meta(null, m.archived(), m.archivedAt(), m.addedAt()) : m);
                return true;
            }
            throw StrategyPoolErrors.notFound("分组不存在");
        });
    }

    /** createGroup 结果（快照 + 新建分组——上游 {**snapshot, group} 形状）。 */
    public record StateWithGroup(State state, Group group) {
    }

    // ------------------------------------------------------------ 内部

    /** 变更模板：读 → 校验/改 → 有变化才写（写 = revision+1 落库）。 */
    private State mutate(Predicate<State> mutation) {
        State state = load();
        boolean changed = mutation.test(state);
        return changed ? write(state) : state;
    }

    /** 读库（无行 → 空状态；jsonb 三段反序列化 + 防御性归一）。 */
    private State load() {
        return repository.find(userContext.currentUserId())
                .map(row -> {
                    List<Group> groups = parseGroups(row.groupsJson());
                    Map<String, Meta> meta = parseMeta(row.metaJson(), groups);
                    return (State) new State(row.revision(), groups,
                            parsePool(row.poolJson(), meta), meta);
                })
                .orElseGet(() -> new State(0, new ArrayList<>(), new ArrayList<>(),
                        new LinkedHashMap<>()));
    }

    /** 写库（revision+1；上游 _write 同语义）。jsonb 段统一 snake 键（与读侧 parse* 对齐）。 */
    private State write(State state) {
        long revision = state.revision() + 1;
        try {
            repository.save(userContext.currentUserId(), revision,
                    JSON.writeValueAsString(state.groups()),
                    JSON.writeValueAsString(state.pool()),
                    metaJson(state.meta()));
        } catch (Exception e) {
            throw new IllegalStateException("策略池写入失败: " + e.getMessage(), e);
        }
        // ui_prefs.strategy_pool 影子（上游 _write 同步维护）：旧版前端只认这个键，
        // 降级回滚靠它恢复池；影子写失败只告警不致命（见 PreferenceWriteExe）。
        preferenceWriteExe.shadowStrategyPool(state.pool());
        return new State(revision, state.groups(), state.pool(), state.meta());
    }

    /** meta → jsonb 文本（snake 键；Meta record 的 accessor 是 camelCase，不可直接序列化）。 */
    private static String metaJson(Map<String, Meta> meta) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        meta.forEach((sid, m) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("group", m.group());
            item.put("archived", m.archived());
            item.put("archived_at", m.archivedAt());
            item.put("added_at", m.addedAt());
            out.put(sid, item);
        });
        return JSON.writeValueAsString(out);
    }

    /** 未登记的策略补库级记录（加入时间 = 现在；已登记幂等）。 */
    private static Meta ensureMeta(State state, String strategyId) {
        return state.meta().computeIfAbsent(strategyId,
                id -> new Meta(null, false, null, now()));
    }

    private static String now() {
        // 上游 datetime.now().isoformat(timespec="seconds")——秒级 ISO（前端按
        // 字符串排序，同格式下字典序 = 时间序）
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static String normalizeGroupName(String name) {
        String normalized = name == null ? "" : name.strip();
        if (normalized.isEmpty()) {
            throw StrategyPoolErrors.invalid("分组名称不能为空");
        }
        if (normalized.length() > MAX_GROUP_NAME_LENGTH) {
            throw StrategyPoolErrors.invalid("分组名称过长（最多 " + MAX_GROUP_NAME_LENGTH + " 字）");
        }
        return normalized;
    }

    private static void requireGroupId(String groupId, List<Group> groups) {
        if (groupId != null && groups.stream().noneMatch(g -> g.id().equals(groupId))) {
            throw StrategyPoolErrors.invalid("分组不存在");
        }
    }

    private static Group findGroup(State state, String groupId) {
        return state.groups().stream().filter(g -> g.id().equals(groupId))
                .findFirst().orElseThrow(() -> StrategyPoolErrors.notFound("分组不存在"));
    }

    /** groups jsonb → List&lt;Group&gt;（防御：坏行跳过——上游 _normalize_state 同语义）。 */
    private static List<Group> parseGroups(String json) {
        List<Group> out = new ArrayList<>();
        for (Object item : parseJson(json, List.class, List.of())) {
            if (item instanceof Map<?, ?> m && m.get("id") instanceof String id
                    && !id.isBlank() && m.get("name") instanceof String name
                    && !name.isBlank()) {
                out.add(new Group(id, name));
            }
        }
        return out;
    }

    /** pool jsonb → List&lt;String&gt;（防御：非串/空/重复跳过；<b>归档优先剔除</b>——上游 validate_snapshot 尾行同语义）。 */
    private static List<String> parsePool(String json, Map<String, Meta> meta) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object item : parseJson(json, List.class, List.of())) {
            if (item instanceof String sid && !sid.isBlank() && seen.add(sid)) {
                Meta m = meta.get(sid);
                if (m == null || !m.archived()) {
                    out.add(sid);
                }
            }
        }
        return out;
    }

    /** meta jsonb → Map（防御：分组悬空归一 null——上游 _normalize_state 同语义；坏值跳过）。 */
    private static Map<String, Meta> parseMeta(String json, List<Group> groups) {
        Map<String, Meta> out = new LinkedHashMap<>();
        Set<String> groupIds = new LinkedHashSet<>();
        for (Group g : groups) {
            groupIds.add(g.id());
        }
        Map<?, ?> raw = parseJson(json, Map.class, Map.of());
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (!(e.getKey() instanceof String sid) || sid.isBlank()
                    || !(e.getValue() instanceof Map<?, ?> m)) {
                continue;
            }
            String group = m.get("group") instanceof String g && !g.isBlank()
                    && groupIds.contains(g) ? g : null;
            boolean archived = Boolean.TRUE.equals(m.get("archived"));
            String archivedAt = m.get("archived_at") instanceof String at && !at.isBlank() ? at : null;
            String addedAt = m.get("added_at") instanceof String aa && !aa.isBlank() ? aa : null;
            out.put(sid, new Meta(group, archived, archivedAt, addedAt));
        }
        return out;
    }

    private static <T> T parseJson(String json, Class<T> type, T fallback) {
        if (json == null || json.isBlank()) {
            return fallback;
        }
        try {
            return JSON.readValue(json, type);
        } catch (Exception e) {
            return fallback;   // 防御性：本仓单写方恒写规范态，坏态不阻断读面
        }
    }
}
