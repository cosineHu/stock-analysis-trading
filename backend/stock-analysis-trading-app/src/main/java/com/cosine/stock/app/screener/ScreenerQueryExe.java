package com.cosine.stock.app.screener;

import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.screener.ScreenerRunRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * screener 缓存读（票 M2-07）：screener_runs 当日快照聚合的查询面——
 * <ul>
 *   <li>缓存日 = 该用户全部运行的 <b>max(as_of)（交易日序）</b>——对历史日补跑
 *       不翻转缓存日；<b>无当日快照 → result 为 null/空而非报错</b>（as_of 变化
 *       由前端比对 as_of 感知）；</li>
 *   <li>today_ever 语义 = 当日<b>任何一次</b>运行命中过的并集（screener_runs
 *       当日快照按 created_at 升序合并，后运行覆盖同行），非仅最新一次；
 *       strategy_ids_by_symbol 例外——TSP 语义为<b>各策略最新一次</b>结果的
 *       symbol → 策略映射（被覆盖的旧命中不入映射）；</li>
 *   <li>进程内 LRU（JDK 自带 LinkedHashMap accessOrder，不引第三方依赖）挡在
 *       查询路径前端；<b>DB 永远是事实源</b>——运行侧写快照后按用户失效，
 *       LRU 只消抖同用户连续读，不承担跨进程一致性。</li>
 * </ul>
 * 用户维度：全部读路径经 {@link UserContextResolver} 按当前登录用户隔离。
 */
@Component
public class ScreenerQueryExe {

    private static final Logger log = LoggerFactory.getLogger(ScreenerQueryExe.class);

    /** LRU 容量（用户数维度；超额淘汰最久访问项）。 */
    static final int LRU_MAX_ENTRIES = 128;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ScreenerRunRepository repository;
    private final UserContextResolver userContext;

    private final Object lock = new Object();
    private final LinkedHashMap<Long, DayCache> lru =
            new LinkedHashMap<>(16, 0.75f, true);

    /**
     * 单策略当日缓存态（snapshot 为 ScreenerResult 形状快照的<b>纯 Java 形</b>：
     * Jackson 2 反序列化后转 Map/List——web 层由 SB4 的 Jackson 3 消息转换器
     * 序列化，JsonNode 直透会被当 Bean 展开元属性，必须在此归一为普通结构）。
     */
    public record CachedRun(String strategyKey, String asOf, int total,
                            Map<String, Object> snapshot, List<Map<String, Object>> rows,
                            Instant createdAt) {
    }

    /** 缓存日聚合。 */
    record DayCache(String asOf, Map<String, CachedRun> latest, List<CachedRun> runsOfDay,
                    long updatedAt) {

        static final DayCache EMPTY = new DayCache(null, Map.of(), List.of(), 0L);
    }

    public ScreenerQueryExe(ScreenerRunRepository repository, UserContextResolver userContext) {
        this.repository = repository;
        this.userContext = userContext;
    }

    // ------------------------------------------------------------ 读面

    /** GET /cached：全策略 rows 全量 + today_ever 并集。 */
    public Map<String, Object> cachedAll() {
        DayCache cache = dayCache();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as_of", cache.asOf());
        Map<String, Object> results = new LinkedHashMap<>();
        Map<String, Object> everMatched = new LinkedHashMap<>();
        Map<String, Object> everRows = new LinkedHashMap<>();
        for (CachedRun run : latestPerStrategy(cache)) {
            Map<String, Object> ever = everRows(cache, run.strategyKey());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("total", run.total());
            entry.put("as_of", run.asOf());
            entry.put("rows", run.rows());
            results.put(run.strategyKey(), entry);
            everMatched.put(run.strategyKey(), ever.keySet().stream().sorted().toList());
            everRows.put(run.strategyKey(), ever);
        }
        body.put("results", results);
        body.put("today_ever_matched", everMatched);
        body.put("today_ever_rows", everRows);
        body.put("updated_at", cache.updatedAt() > 0 ? cache.updatedAt() : null);
        return body;
    }

    /** GET /cached-summary：全策略摘要 + today_ever 计数。 */
    public Map<String, Object> cachedSummary() {
        DayCache cache = dayCache();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as_of", cache.asOf());
        Map<String, Object> results = new LinkedHashMap<>();
        Map<String, Object> everCounts = new LinkedHashMap<>();
        for (CachedRun run : latestPerStrategy(cache)) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("total", run.total());
            entry.put("as_of", run.asOf());
            results.put(run.strategyKey(), entry);
            everCounts.put(run.strategyKey(), countSymbols(cache, run.strategyKey()));
        }
        body.put("results", results);
        body.put("today_ever_counts", everCounts);
        body.put("updated_at", cache.updatedAt() > 0 ? cache.updatedAt() : null);
        return body;
    }

    /**
     * GET /cached-result/{strategyId}：单策略最新快照 + 该策略 today_ever 行 +
     * 当日全策略「symbol → 命中策略列表」映射。
     */
    public Map<String, Object> cachedResult(String strategyId) {
        DayCache cache = dayCache();
        CachedRun latest = cache.latest().get(strategyId);
        Map<String, Object> body = new LinkedHashMap<>();
        if (latest == null) {
            body.put("result", null);
            body.put("today_ever_rows", null);
        } else {
            body.put("result", latest.snapshot());
            body.put("today_ever_rows", everRows(cache, strategyId));
        }
        Map<String, List<String>> bySymbol = new TreeMap<>();
        for (CachedRun run : latestPerStrategy(cache)) {
            // TSP 语义：只统计各策略<b>最新一次</b>结果（当日被覆盖的旧命中不入映射）
            for (Map<String, Object> row : run.rows()) {
                Object symbol = row.get("symbol");
                if (symbol == null) {
                    continue;
                }
                List<String> ids = bySymbol.computeIfAbsent(symbol.toString(), k -> new ArrayList<>());
                if (!ids.contains(run.strategyKey())) {
                    ids.add(run.strategyKey());
                }
            }
        }
        body.put("strategy_ids_by_symbol", bySymbol);
        body.put("updated_at", cache.updatedAt() > 0 ? cache.updatedAt() : null);
        return body;
    }

    // ------------------------------------------------------ LRU 前端缓冲

    /** 运行侧失效入口（ScreenerRunExe.persist 后调用）：下次读强制回源 DB。 */
    public void evictCache(long userId) {
        synchronized (lock) {
            lru.remove(userId);
        }
    }

    private DayCache dayCache() {
        long userId = userContext.currentUserId();
        synchronized (lock) {
            DayCache cached = lru.get(userId);
            if (cached != null) {
                return cached;
            }
        }
        DayCache loaded = loadDayCache(userId);
        synchronized (lock) {
            lru.put(userId, loaded);
            while (lru.size() > LRU_MAX_ENTRIES) {
                Long eldest = lru.entrySet().iterator().next().getKey();
                lru.remove(eldest);
            }
            return loaded;
        }
    }

    private DayCache loadDayCache(long userId) {
        var maxDay = repository.maxAsOfDay(userId);
        if (maxDay.isEmpty()) {
            return DayCache.EMPTY;
        }
        List<CachedRun> runs = new ArrayList<>();
        long updatedAt = 0L;
        for (ScreenerRunRepository.ScreenerRunRow row : repository.forDay(userId, maxDay.get())) {
            try {
                JsonNode node = JSON.readTree(row.snapshotJson());
                Map<String, Object> snapshot = JSON.convertValue(node, Map.class);
                runs.add(new CachedRun(row.strategyKey(), row.asOf().toString(),
                        row.rowCount(), snapshot, rowsOf(snapshot), row.createdAt()));
            } catch (IOException | IllegalArgumentException e) {
                // 损坏快照跳过不阻断（数据为自写，理论态）：缓存读路径不得因单行裸 500
                log.warn("screener snapshot deserialize failed, skip: id={}", row.id(), e);
                continue;
            }
            updatedAt = Math.max(updatedAt, row.createdAt().toEpochMilli());
        }
        Map<String, CachedRun> latest = new LinkedHashMap<>();
        for (CachedRun run : runs) {   // created_at 升序 → 后写覆盖（当日最新一次）
            latest.put(run.strategyKey(), run);
        }
        return new DayCache(maxDay.get().toString(), Map.copyOf(latest),
                List.copyOf(runs), updatedAt);
    }

    // ---------------------------------------------------------- 聚合辅助

    private static List<CachedRun> latestPerStrategy(DayCache cache) {
        List<CachedRun> runs = new ArrayList<>(cache.latest().values());
        runs.sort(Comparator.comparing(CachedRun::strategyKey));
        return runs;
    }

    /** 该策略当日并集行（symbol → row，后运行覆盖——保留最新价格）。 */
    private static Map<String, Object> everRows(DayCache cache, String strategyKey) {
        Map<String, Object> merged = new LinkedHashMap<>();
        for (CachedRun run : cache.runsOfDay()) {
            if (!run.strategyKey().equals(strategyKey)) {
                continue;
            }
            for (Map<String, Object> row : run.rows()) {
                Object symbol = row.get("symbol");
                if (symbol != null) {
                    merged.put(symbol.toString(), row);
                }
            }
        }
        return merged;
    }

    private static int countSymbols(DayCache cache, String strategyKey) {
        return everRows(cache, strategyKey).size();
    }

    /** 快照 rows 数组（防御缺键/形态漂移）。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rowsOf(Map<String, Object> snapshot) {
        Object rows = snapshot.get("rows");
        return rows instanceof List ? (List<Map<String, Object>>) rows : List.of();
    }
}
