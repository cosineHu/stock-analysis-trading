package com.cosine.stock.app.watchlist;

import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.WatchlistErrors;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.watchlist.WatchlistGroupColor;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository.GroupRow;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository.ItemRow;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * watchlist 自选 CRUD + 分组族用例（票 M3-01，api-contract §2.4 核心端点后端）。
 * 语义逐条镜像 TSP app/services/watchlist.py（port-trace 同票登记）：
 *
 * <ul>
 *   <li><b>顺序</b>：列表序 = sort 升序（「新加在前」）；add/batch 每个处理过的标的
 *       依次移到最前（TSP insert(0,…) 的净效果 = 批内末位输入者居首）；置顶 =
 *       单标的移到最前，其余保持相对次序；</li>
 *   <li><b>重复添加 = 幂等合并</b>：保留既有全部分组、并入尚未属于的传入分组，
 *       note 重写、added_at 刷新、位置提到最前；added 只数净新增（UNIQUE 兜底）；</li>
 *   <li><b>分组成员关系 = M:N</b>：group_ids 数组（空数组 = 未分组）；
 *       PUT /{symbol}/group 为互斥设定（仅保留此组 / null = 移出全部分组）；
 *       members 端点为增/摘单组标签（不影响其他分组）；删组/清组 = 全员摘标签
 *       （删组另移除定义），标的实体保留；</li>
 *   <li><b>分组栏</b>：新建追加到末尾；reorder 按 ordered_ids 全量重排（集合
 *       不一致 fail-closed 400）；改名/改色；用户内 casefold 唯一名；颜色 12 色枚举
 *       （{@link WatchlistGroupColor}）；</li>
 *   <li><b>symbol 出入参归一</b>（ADR-0003）：裸 6 位代码按首位推断交易所后缀，
 *       thscode canonical 入库；加自选遇不合法代码 fail-closed 400；
 *       删除/置顶对不存在标的静默 200（TSP filter 语义）；成员/归属操作引用
 *       不存在分组 → 400（TSP _validate_group_id → ValueError，先于标的校验）；
 *       分组定义/标的路径定位不存在 → 404（TSP KeyError，GlobalExceptionHandler
 *       按码映射）；</li>
 *   <li><b>用户隔离</b>：全部操作经 {@link UserContextResolver} 按当前登录用户
 *       收敛，SQL 谓词层携带 user_id。</li>
 * </ul>
 *
 * <p>返回行形状（WatchlistEntry，docs/api-contract §2.4）：symbol/added_at/note/
 * name/group_ids——name 恒 null（M2 C1 口径：instruments 名称表未建，不臆造），
 * group_ids 为字符串 id 数组（空数组 = 未分组）。
 */
@Component
public class WatchlistExe {

    /** 分组名上限（TSP _MAX_GROUP_NAME_LENGTH）。 */
    public static final int MAX_GROUP_NAME_LENGTH = 24;

    /** note 上限（廉价护栏：列表接口全量回显 note，防单条超长放大存储与响应）。 */
    public static final int MAX_NOTE_LENGTH = 200;

    /** batch 上限（自选为用户内小集合，批量加按数百封顶）。 */
    public static final int MAX_BATCH_SIZE = 500;

    private final WatchlistRepository repository;
    private final UserContextResolver userContext;
    private final ParquetInstrumentsRepository instruments;
    private final ParquetEnrichedRepository enrichedRepository;

    public WatchlistExe(WatchlistRepository repository, UserContextResolver userContext,
                        ParquetInstrumentsRepository instruments,
                        ParquetEnrichedRepository enrichedRepository) {
        this.repository = repository;
        this.userContext = userContext;
        this.instruments = instruments;
        this.enrichedRepository = enrichedRepository;
    }

    /** 批量添加结果（entries = 操作后的全量列表，added = 净新增数）。 */
    public record AddOutcome(List<Map<String, Object>> entries, int added) {
    }

    public record CreateGroupOutcome(List<Map<String, Object>> groups,
                                     Map<String, Object> group) {
    }

    public record DeleteGroupOutcome(List<Map<String, Object>> groups,
                                     List<Map<String, Object>> entries) {
    }

    // ------------------------------------------------------------ 自选 CRUD

    /** GET /api/watchlist：全量条目（列表序）。 */
    public List<Map<String, Object>> listEntries() {
        return entries(userContext.currentUserId());
    }

    /** POST /api/watchlist：单加（batch 的单元素形；symbol 必填 fail-closed）。 */
    public List<Map<String, Object>> add(String symbol, String note, String groupId) {
        if (symbol == null || symbol.isBlank()) {
            throw WatchlistErrors.symbolInvalid(symbol);
        }
        return addBatch(List.of(symbol), note, groupId, null).entries();
    }

    /**
     * POST /api/watchlist/batch：批量添加（group_id 单组 / group_ids 多组可并用，
     * 内部去重、逐组校验存在性——TSP add_batch 同语义）。
     */
    public AddOutcome addBatch(List<String> symbols, String note, String groupId,
                               List<String> groupIds) {
        if (symbols == null) {
            throw WatchlistErrors.symbolsMissing();
        }
        if (symbols.size() > MAX_BATCH_SIZE) {
            throw WatchlistErrors.batchTooLarge(symbols.size());
        }
        String normalizedNote = note == null ? "" : note;
        if (normalizedNote.length() > MAX_NOTE_LENGTH) {
            throw WatchlistErrors.noteTooLong();
        }
        long userId = userContext.currentUserId();
        List<Long> applyIds = resolveApplyGroupIds(userId, groupId, groupIds);

        // TSP 列表手术镜像：既有列表载入 → 逐输入标的「先摘后插 0 位」→ 全量写回 sort
        List<ItemRow> arranged = new ArrayList<>(repository.items(userId));
        Set<Long> readdedIds = new LinkedHashSet<>();
        int added = 0;
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : symbols) {
            if (raw == null || raw.isBlank()) {
                throw WatchlistErrors.symbolInvalid(raw);
            }
            String symbol = normalizeSymbol(raw);
            if (!seen.add(symbol)) {
                continue;   // 批内去重（TSP 首个插入后余者视作 existing 同语义）
            }
            Optional<ItemRow> existing = arranged.stream()
                    .filter(item -> item.symbol().equals(symbol))
                    .findFirst();
            if (existing.isEmpty()) {
                added++;
            } else {
                readdedIds.add(existing.get().id());
            }
            arranged.removeIf(item -> item.symbol().equals(symbol));
            List<Long> mergedGroupIds = merge(existing.map(ItemRow::groupIds).orElse(List.of()),
                    applyIds);
            arranged.add(0, new ItemRow(
                    existing.map(ItemRow::id).orElse(-1L), userId, symbol, normalizedNote,
                    0, mergedGroupIds, existing.map(ItemRow::addedAt).orElse(null),
                    existing.map(ItemRow::positionFlag).orElse(false)));
        }
        persistArrangement(userId, arranged, readdedIds);
        // DB 回读投影：新行 added_at=now()、重加行 added_at 已刷新——内存行缺这些值
        return new AddOutcome(entries(repository.items(userId)), added);
    }

    /** DELETE /api/watchlist：清空（返回移除数量）。 */
    public int clearAll() {
        return repository.deleteAllItems(userContext.currentUserId());
    }

    /** DELETE /api/watchlist/{symbol}：删除单条（不存在 → 静默返回现状，TSP 同语义）。 */
    public List<Map<String, Object>> remove(String symbol) {
        long userId = userContext.currentUserId();
        repository.deleteItem(userId, normalizeSymbol(symbol));
        return entries(userId);
    }

    /** POST /api/watchlist/{symbol}/top：置顶（不存在 → 原样返回，TSP 同语义）。 */
    public List<Map<String, Object>> moveToTop(String symbol) {
        long userId = userContext.currentUserId();
        String normalized = normalizeSymbol(symbol);
        List<ItemRow> items = repository.items(userId);
        Optional<ItemRow> target = items.stream()
                .filter(item -> item.symbol().equals(normalized))
                .findFirst();
        if (target.isPresent()) {
            List<ItemRow> arranged = new ArrayList<>(items);
            arranged.remove(target.get());
            arranged.add(0, target.get());
            persistArrangement(userId, arranged, Set.of());
            return entries(arranged);
        }
        return entries(items);
    }

    /**
     * PUT /api/watchlist/{symbol}/position：标记/取消持仓（V32 条目布尔位，非分组
     * 语义——「持仓」页签由前端按 position_flag 谓词过滤；不存在标的 → 404，
     * 与 group 归属操作同口径）。
     */
    public List<Map<String, Object>> setPosition(String symbol, boolean flag) {
        long userId = userContext.currentUserId();
        String normalized = requireSymbol(userId, symbol);
        repository.item(userId, normalized)
                .ifPresent(item -> repository.updateItemPositionFlag(item.id(), userId, flag));
        return entries(userId);
    }

    // ------------------------------------------------------------ 分组归属

    /** PUT /api/watchlist/{symbol}/group：互斥设定分组（null = 移出全部分组）。 */
    public List<Map<String, Object>> setGroup(String symbol, String groupId) {
        long userId = userContext.currentUserId();
        // TSP 校验序：先组（ValueError 400）后标的（KeyError 404）
        List<Long> replacement = groupId == null
                ? List.of()
                : List.of(referencedGroupId(userId, groupId));
        String normalized = requireSymbol(userId, symbol);
        repository.item(userId, normalized)
                .ifPresent(item -> repository.updateItemGroupIds(item.id(), userId, replacement));
        return entries(userId);
    }

    /** POST /api/watchlist/groups/{groupId}/members/{symbol}：并入单组（保其余分组）。 */
    public List<Map<String, Object>> addToGroup(String groupId, String symbol) {
        long userId = userContext.currentUserId();
        long gid = referencedGroupId(userId, groupId);
        String normalized = requireSymbol(userId, symbol);
        repository.item(userId, normalized).ifPresent(item -> {
            if (!item.groupIds().contains(gid)) {
                List<Long> merged = new ArrayList<>(item.groupIds());
                merged.add(gid);
                repository.updateItemGroupIds(item.id(), userId, merged);
            }
        });
        return entries(userId);
    }

    /** DELETE /api/watchlist/groups/{groupId}/members/{symbol}：摘单组标签（标的保留）。 */
    public List<Map<String, Object>> removeFromGroup(String groupId, String symbol) {
        long userId = userContext.currentUserId();
        long gid = referencedGroupId(userId, groupId);
        String normalized = requireSymbol(userId, symbol);
        repository.item(userId, normalized).ifPresent(item -> {
            if (item.groupIds().contains(gid)) {
                List<Long> stripped = new ArrayList<>(item.groupIds());
                stripped.remove(Long.valueOf(gid));
                repository.updateItemGroupIds(item.id(), userId, stripped);
            }
        });
        return entries(userId);
    }

    /**
     * POST /api/watchlist/groups/{sourceGroupId}/transfer：跨分组批量移动/复制
     * （上游 services/watchlist.py {@code transfer_members} 逐条语义）。
     *
     * <p><b>全或无</b>：先校验全部所选标的仍在自选、且确实属于来源分组，任一不满足
     * 即整批拒绝——不做部分写入（上游「过期的来源或选择不产生部分写入」）。批量写
     * 在单事务内完成（{@code @Transactional}），异常回滚。
     *
     * @param sourceGroupId 来源：真实分组 id / {@code all}（全部自选，仅可复制）/ {@code ungrouped}
     * @param targetGroupId 目标分组（须存在且不等于来源）
     * @param symbols       所选标的（去重后非空）
     * @param action        {@code move} 移入（摘来源标签）| {@code copy} 复制（保来源标签）
     */
    @Transactional
    public TransferOutcome transferMembers(String sourceGroupId, String targetGroupId,
                                           List<String> symbols, String action) {
        if (!"move".equals(action) && !"copy".equals(action)) {
            throw WatchlistErrors.transferRejected("请选择自选标的及有效的分组操作");
        }
        if (symbols == null || symbols.isEmpty()) {
            throw WatchlistErrors.transferRejected("请选择自选标的及有效的分组操作");
        }
        long userId = userContext.currentUserId();
        // 上游校验序：先确定来源规则（纯字符串判断、不查库），再校验目标组存在性
        if (Objects.equals(sourceGroupId, targetGroupId)) {
            throw WatchlistErrors.transferRejected("请选择其他目标分组");
        }
        if ("all".equals(sourceGroupId) && !"copy".equals(action)) {
            throw WatchlistErrors.transferRejected("请先选中要移出的分组");
        }
        if ("ungrouped".equals(sourceGroupId) && !"move".equals(action)) {
            throw WatchlistErrors.transferRejected("未分组标的请选择移动到目标分组");
        }
        long target = referencedGroupId(userId, targetGroupId);
        boolean realSource = sourceGroupId != null
                && !"all".equals(sourceGroupId) && !"ungrouped".equals(sourceGroupId);
        long source = realSource ? referencedGroupId(userId, sourceGroupId) : -1L;

        // 一次读出全部自选行（批量写前先做完整校验，避免部分写入）
        Map<String, ItemRow> bySymbol = new LinkedHashMap<>();
        for (ItemRow item : repository.items(userId)) {
            bySymbol.put(item.symbol(), item);
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (String raw : symbols) {
            String normalized = requireSymbol(userId, raw);
            wanted.add(normalized);
        }
        for (String symbol : wanted) {
            if (!bySymbol.containsKey(symbol)) {
                throw WatchlistErrors.transferRejected("所选标的已不在自选中，请刷新后重试");
            }
        }
        int changed = 0;
        for (String symbol : wanted) {
            ItemRow item = bySymbol.get(symbol);
            List<Long> previous = item.groupIds();
            boolean inSource = switch (sourceGroupId == null ? "" : sourceGroupId) {
                case "all" -> true;
                case "ungrouped" -> previous.isEmpty();
                default -> previous.contains(source);
            };
            if (!inSource) {
                throw WatchlistErrors.transferRejected("分组成员已变化，请刷新后重新选择");
            }
            List<Long> members = new ArrayList<>();
            for (Long gid : previous) {
                // move：摘掉来源标签（all 分支的 source=-1 不会匹配任何组）；copy：全保留
                if ("move".equals(action) && realSource && gid == source) {
                    continue;
                }
                members.add(gid);
            }
            if (!members.contains(target)) {
                members.add(target);
            }
            if (!members.equals(previous)) {
                repository.updateItemGroupIds(item.id(), userId, members);
                changed++;
            }
        }
        return new TransferOutcome(entries(userId), changed);
    }

    /** 批量转移结果（上游 {symbols, changed}；changed = 实际发生变更的标的数）。 */
    public record TransferOutcome(List<Map<String, Object>> entries, int changed) {
    }

    // ------------------------------------------------------------ 分组栏

    /** GET /api/watchlist/groups：全部分组（分组栏序）。 */
    public List<Map<String, Object>> listGroups() {
        List<Map<String, Object>> groups = groupShapes(repository.groups(userContext.currentUserId()));
        // 分组统计（参考「行情小助手」groups 面：count + avgChange——用户目标
        // 2026-09-13）：组内成员最近交易日 change_pct 均值（enriched 口径）
        try {
            enrichGroupStats(groups);
        } catch (RuntimeException e) {
            // 统计失败不影响分组面本体：无 count/avg 字段照常返回
        }
        return groups;
    }

    /**
     * 分组统计（参考「行情小助手」groups 面：count + avg_change_pct）：
     * 组内成员最近交易日涨跌幅均值（enriched 最新分区对前日分区前复权收口径）。
     */
    private void enrichGroupStats(List<Map<String, Object>> groups) {
        List<ItemRow> items = repository.items(userContext.currentUserId());
        if (items.isEmpty() || groups.isEmpty()) {
            return;
        }
        var partitions = enrichedRepository.partitionDatesDesc();
        if (partitions.size() < 2) {
            return;
        }
        Map<String, Double> prevClose = new HashMap<>();
        for (var row : enrichedRepository.readPartitionAll(partitions.get(1))) {
            prevClose.put(row.symbol(), row.close());
        }
        Map<String, Double> changeBySymbol = new HashMap<>();
        for (var row : enrichedRepository.readPartitionAll(partitions.get(0))) {
            Double pc = prevClose.get(row.symbol());
            if (pc != null && pc != 0) {
                changeBySymbol.put(row.symbol(), (row.close() - pc) / pc * 100);
            }
        }
        for (Map<String, Object> g : groups) {
            long gid = Long.parseLong(String.valueOf(g.get("id")));
            double sum = 0;
            int n = 0;
            int count = 0;
            for (ItemRow item : items) {
                if (!item.groupIds().contains(gid)) {
                    continue;
                }
                count++;
                Double chg = changeBySymbol.get(item.symbol());
                if (chg != null) {
                    sum += chg;
                    n++;
                }
            }
            g.put("count", count);
            g.put("avg_change_pct", n == 0 ? null : Math.round(sum / n * 100.0) / 100.0);
        }
    }

    /** POST /api/watchlist/groups：新建（追加到末尾）。 */
    public CreateGroupOutcome createGroup(String name, String color) {
        long userId = userContext.currentUserId();
        String normalized = normalizeGroupName(name);
        WatchlistGroupColor parsedColor = WatchlistGroupColor.parse(color);
        requireGroupNameFree(userId, normalized, -1);
        long id = repository.insertGroup(userId, normalized, parsedColor.code());
        List<GroupRow> groups = repository.groups(userId);
        return new CreateGroupOutcome(groupShapes(groups), groupShape(
                groups.stream().filter(g -> g.id() == id).findFirst().orElseThrow()));
    }

    /** PUT /api/watchlist/groups/reorder：按给定 id 顺序全量重排。 */
    public List<Map<String, Object>> reorderGroups(List<String> orderedIds) {
        long userId = userContext.currentUserId();
        List<GroupRow> groups = repository.groups(userId);
        Set<Long> existingIds = groups.stream().map(GroupRow::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        List<Long> ordered = new ArrayList<>();
        for (String raw : orderedIds == null ? List.<String>of() : orderedIds) {
            Long gid = parseGroupId(raw);
            // TSP：id 集合与现有分组不一致 → ValueError 400（非路径定位，不走 404）
            if (gid == null || !existingIds.contains(gid)) {
                throw WatchlistErrors.groupReorderMismatch();
            }
            ordered.add(gid);
        }
        if (ordered.size() != existingIds.size() || !existingIds.equals(new LinkedHashSet<>(ordered))) {
            throw WatchlistErrors.groupReorderMismatch();
        }
        for (int i = 0; i < ordered.size(); i++) {
            repository.updateGroupSort(ordered.get(i), userId, i);
        }
        return groupShapes(repository.groups(userId));
    }

    /** PUT /api/watchlist/groups/{groupId}：改名/改色（color null = 保留现值）。 */
    public List<Map<String, Object>> renameGroup(String groupId, String name, String color) {
        long userId = userContext.currentUserId();
        // TSP 校验序：先名（ValueError 400）后组（KeyError 404）
        String normalized = normalizeGroupName(name);
        long gid = pathGroupId(userId, groupId);
        requireGroupNameFree(userId, normalized, gid);
        String colorCode = color == null || color.isBlank()
                ? null
                : WatchlistGroupColor.parse(color).code();
        repository.updateGroup(userId, gid, normalized, colorCode);
        return groupShapes(repository.groups(userId));
    }

    /** DELETE /api/watchlist/groups/{groupId}：删组（定义移除 + 全员摘标签）。 */
    public DeleteGroupOutcome deleteGroup(String groupId) {
        long userId = userContext.currentUserId();
        long gid = pathGroupId(userId, groupId);
        repository.stripGroupFromItems(userId, gid);
        repository.deleteGroup(userId, gid);
        return new DeleteGroupOutcome(groupShapes(repository.groups(userId)), entries(userId));
    }

    /** POST /api/watchlist/groups/{groupId}/clear：清空成员（分组定义保留）。 */
    public List<Map<String, Object>> clearGroup(String groupId) {
        long userId = userContext.currentUserId();
        long gid = pathGroupId(userId, groupId);
        repository.stripGroupFromItems(userId, gid);
        return entries(userId);
    }

    // ------------------------------------------------------------- 内部

    private List<Map<String, Object>> entries(long userId) {
        return entries(repository.items(userId));
    }

    private List<Map<String, Object>> entries(List<ItemRow> items) {
        // 名称面（用户反馈 2026-09-13：web 自选页无名称）：instruments 真名接入，
        // 缺位如实 null（不臆造）——rt_name 不可用时段桌面自选页有名称可显
        Map<String, String> names = instruments.namesBySymbol(
                items.stream().map(ItemRow::symbol).toList());
        List<Map<String, Object>> out = new ArrayList<>(items.size());
        for (ItemRow item : items) {
            out.add(entryShape(item, names.get(item.symbol())));
        }
        return out;
    }

    /** WatchlistEntry 契约形状（§2.4；name=instruments 真名，缺位 null 不臆造）。 */
    public static Map<String, Object> entryShape(ItemRow item, String name) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("symbol", item.symbol());
        entry.put("added_at", item.addedAt() == null
                ? null : item.addedAt().truncatedTo(ChronoUnit.SECONDS).toString());
        entry.put("note", item.note());
        entry.put("name", name == null || name.isBlank() ? null : name);
        entry.put("group_ids", item.groupIds().stream().map(String::valueOf).toList());
        entry.put("position_flag", item.positionFlag());
        return entry;
    }

    private static List<Map<String, Object>> groupShapes(List<GroupRow> groups) {
        List<Map<String, Object>> out = new ArrayList<>(groups.size());
        for (GroupRow group : groups) {
            out.add(groupShape(group));
        }
        return out;
    }

    /** WatchlistGroup 契约形状（§2.4；id 为字符串）。 */
    public static Map<String, Object> groupShape(GroupRow group) {
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("id", String.valueOf(group.id()));
        shape.put("name", group.name());
        shape.put("color", group.color());
        return shape;
    }

    /**
     * 排列写回：新条目插入，其余逐行写回 sort；重加行（readdedIds）额外覆盖
     * note/added_at（TSP insert(0,{added_at: now, note: note, …}) 的整体替换语义）。
     */
    private void persistArrangement(long userId, List<ItemRow> arranged, Set<Long> readdedIds) {
        if (arranged.isEmpty()) {
            return;
        }
        long watchlistId = repository.watchlistId(userId);
        for (int i = 0; i < arranged.size(); i++) {
            ItemRow item = arranged.get(i);
            if (item.id() < 0) {
                repository.insertItem(watchlistId, userId, item.symbol(), item.note(),
                        i, item.groupIds());
            } else if (readdedIds.contains(item.id())) {
                repository.touchItem(item.id(), userId, item.note(), i);
                repository.updateItemGroupIds(item.id(), userId, item.groupIds());
            } else {
                repository.updateItemSort(item.id(), userId, i);
            }
        }
    }

    /** add/batch 的初始分组集：单组/多组并集去重，逐组校验存在性（TSP 同语义）。 */
    private List<Long> resolveApplyGroupIds(long userId, String groupId, List<String> groupIds) {
        LinkedHashSet<Long> applyIds = new LinkedHashSet<>();
        if (groupIds != null) {
            for (String raw : groupIds) {
                applyIds.add(referencedGroupId(userId, raw));
            }
        }
        if (groupId != null) {
            applyIds.add(referencedGroupId(userId, groupId));
        }
        return List.copyOf(applyIds);
    }

    /** 既有的分组并入新的（保既有序，新组追加在后）。 */
    private static List<Long> merge(List<Long> current, List<Long> applyIds) {
        LinkedHashSet<Long> merged = new LinkedHashSet<>(current);
        merged.addAll(applyIds);
        return List.copyOf(merged);
    }

    /** symbol 入参归一：裸代码 → thscode canonical；不合法 fail-closed 400。 */
    private static String normalizeSymbol(String raw) {
        try {
            return Thscode.normalize(raw);
        } catch (IllegalArgumentException e) {
            throw WatchlistErrors.symbolInvalid(raw);
        }
    }

    /** 成员/归属操作的被操作标的须已存在（TSP KeyError → 404）。 */
    private String requireSymbol(long userId, String symbol) {
        String normalized = normalizeSymbol(symbol);
        if (repository.item(userId, normalized).isEmpty()) {
            throw WatchlistErrors.symbolNotFound(normalized);
        }
        return normalized;
    }

    /** 请求体引用的分组 id：不合法/不存在 → 400（TSP _validate_group_id → ValueError）。 */
    private long referencedGroupId(long userId, String groupId) {
        Long gid = parseGroupId(groupId);
        if (gid == null) {
            throw WatchlistErrors.groupUnknown(groupId);
        }
        requireGroup(userId, gid);
        return gid;
    }

    /** 路径定位的分组 id：不合法或不存在 → 404（TSP KeyError）。 */
    private long pathGroupId(long userId, String groupId) {
        Long gid = parseGroupId(groupId);
        if (gid == null || repository.group(userId, gid).isEmpty()) {
            throw WatchlistErrors.groupNotFound(groupId);
        }
        return gid;
    }

    /** 分组 id 文本解析（null/非数字 → null，由调用面归口 404/400）。 */
    private static Long parseGroupId(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(groupId.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void requireGroup(long userId, long gid) {
        if (repository.group(userId, gid).isEmpty()) {
            throw WatchlistErrors.groupUnknown(String.valueOf(gid));
        }
    }

    /** 分组名归一：去首尾空白、非空、≤ 上限（TSP _normalize_group_name）。 */
    private static String normalizeGroupName(String name) {
        String normalized = name == null ? "" : name.trim();
        if (normalized.isEmpty()) {
            throw WatchlistErrors.groupNameInvalid("不能为空");
        }
        if (normalized.length() > MAX_GROUP_NAME_LENGTH) {
            throw WatchlistErrors.groupNameInvalid("不能超过 " + MAX_GROUP_NAME_LENGTH + " 个字符");
        }
        return normalized;
    }

    /** 用户内分组名 casefold 唯一（excludeSelf 供改名跳过自身）。 */
    private void requireGroupNameFree(long userId, String normalized, long excludeId) {
        String folded = normalized.toLowerCase(Locale.ROOT);
        boolean taken = repository.groups(userId).stream()
                .anyMatch(group -> group.id() != excludeId
                        && group.name().toLowerCase(Locale.ROOT).equals(folded));
        if (taken) {
            throw WatchlistErrors.groupNameTaken(normalized);
        }
    }
}
