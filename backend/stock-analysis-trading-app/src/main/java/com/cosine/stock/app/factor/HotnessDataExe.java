package com.cosine.stock.app.factor;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.domain.market.HotListRow;
import com.cosine.stock.domain.market.HotRankTrendRow;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoHotListNormalizer;
import com.cosine.stock.infrastructure.storage.hotness.FuyaoHotSnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 热度数据面执行器（票 M4-08）：per-user key 按需拉取 fuyao 热榜/飙升榜/个股
 * 排名走势 + 进程内 TTL 正负缓存（AnomalyReasonExe 同款模式）+ 快照累积时序表
 * （V19 fuyao_hot_snapshots，全局共享——热榜排名属市场客观数据）。
 *
 * <p><b>尽力而为语义（声明，AnomalyReasonExe 同款）</b>：失败不追加阻塞、不重试
 * 风暴；但单飞冷调用最坏可阻塞同 (userId, board) 的并发等待者约 4×响应超时+3.5s
 * 退避（数十秒量级，AnomalyReasonExe 同型声明的如实化）——面板装配热路径调用
 * {@code HotnessColumnLoader.inject} 时首次冷拉取承担该延迟。
 * 任何失败（无 key/
 * 3002 未就绪/网络错误/退避耗尽/畸形响应）→ 负缓存整个 TTL 窗（同一(用户,榜型)
 * 至多一次上游调用——「不重试风暴」收口），绝不抛出、绝不阻塞调用方；无 key
 * 零网络调用（连客户端都不触碰）。
 *
 * <p><b>单飞（single-flight）</b>：同一 (userId, board) 并发 refresh 合并为一次
 * 拉取（per-key 锁 holder，首个调用者执行、其余共享结果）——列装载在面板装配
 * 热路径上，防并发放大。
 *
 * <p><b>密钥链（per-user 声明）</b>：user_secrets("fuyao") 优先 → env
 * FUYAO_API_KEY 兜底（MarketDumpImporter.resolveApiKey 同链——「拉取触发者需有
 * fuyao key，无 key 不触发」工单语义；AnomalyReasonExe 的 SYSTEM 池链不适用，
 * 热度是用户数据面而非全局管道，CONTEXT.md「热度因子」）。key 仅在调用瞬间
 * 使用，不进缓存。
 *
 * <p><b>不建全局周期管道</b>（工单/spec 决议 Q8）：无 @Scheduled——拉取仅由
 * 用户面动作触发（列装载前 refresh / 显式 rankTrend 查询）；累积产物全局共享，
 * 无 key 用户读已有累积历史（列装载不触发拉取，评估路径零网络）。
 *
 * <p><b>缓存键与 TTL</b>：(userId, board) 键控——榜单是「上游当日响应」（低频
 * 变化），短 TTL 正缓存允许（AnomalyReasonExe/LadderOfficialExe 同模式）；默认
 * 300s（app.factor.hotness.cache-ttl-sec）。排名走势为显式区间查询（天然唯一），
 * 不缓存直连（负缓存仅覆盖列表族）。
 */
@Component
public class HotnessDataExe {

    /** 榜型（快照累积表 board 维度；两榜排名逻辑不同，契约禁止互替）。 */
    public enum Board {
        HOT("hot"), SKYROCKET("skyrocket");

        private final String wire;

        Board(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    static final String ENV_FUYAO_KEY = "FUYAO_API_KEY";
    static final String PROVIDER_KEY = "fuyao";

    /** 默认缓存 TTL（秒）：榜单低频变化，保守 300s（AnomalyReasonExe 同值）。 */
    public static final long DEFAULT_CACHE_TTL_SEC = 300;

    /** 默认保留窗口（天）：上游排名走势可查窗口为最近一年。 */
    public static final int DEFAULT_RETENTION_DAYS = 365;

    private static final Logger log = LoggerFactory.getLogger(HotnessDataExe.class);

    private final FuyaoClient fuyao;
    private final UserSecretProvider userSecrets;
    private final FuyaoHotSnapshotRepository repository;
    private final Clock clock;
    private final long cacheTtlMs;
    private final int retentionDays;
    private final FuyaoHotListNormalizer normalizer = new FuyaoHotListNormalizer();

    /** (userId|board) → 缓存条目（正值 = 榜单行；empty = 无 key/失败负缓存，同样占 TTL）。 */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    /** 单飞 holder：(userId|board) → 进行中/已完成拉取（首个调用者执行，其余共享）。 */
    private final ConcurrentHashMap<String, Object> inFlight = new ConcurrentHashMap<>();

    public HotnessDataExe(FuyaoClient fuyao,
                          UserSecretProvider userSecrets,
                          FuyaoHotSnapshotRepository repository,
                          Clock clock,
                          @Value("${app.factor.hotness.cache-ttl-sec:"
                                  + DEFAULT_CACHE_TTL_SEC + "}") long cacheTtlSec,
                          @Value("${app.factor.hotness.retention-days:"
                                  + DEFAULT_RETENTION_DAYS + "}") int retentionDays) {
        this.fuyao = fuyao;
        this.userSecrets = userSecrets;
        this.repository = repository;
        this.clock = clock;
        this.cacheTtlMs = Duration.ofSeconds(Math.max(1, cacheTtlSec)).toMillis();
        this.retentionDays = Math.max(1, retentionDays);
    }

    /**
     * 按需拉取热股榜（TTL 缓存 + 单飞 + 累积）。返回今日榜单（thscodes → 行；
     * 无 key/失败/未就绪 → empty，不抛出）。
     */
    public Map<String, HotListRow> refresh(long userId) {
        return refresh(userId, Board.HOT);
    }

    /** 同上，榜型可选（两榜各自键控缓存）。 */
    public Map<String, HotListRow> refresh(long userId, Board board) {
        String cacheKey = userId + "|" + board.wire();
        long now = clock.millis();
        CacheEntry entry = cache.get(cacheKey);
        if (entry != null && now - entry.fetchedAtMs() < cacheTtlMs) {
            return entry.rows();
        }
        Holder holder = (Holder) inFlight.computeIfAbsent(cacheKey, k -> new Holder());
        synchronized (holder) {
            if (!holder.done) {
                holder.rows = fetchAndAccumulate(userId, board);
                holder.done = true;
                cache.put(cacheKey, new CacheEntry(clock.millis(), holder.rows));
            }
        }
        inFlight.remove(cacheKey, holder);
        return holder.rows;
    }

    /**
     * 个股热榜排名走势（显式区间查询 + 累积进同一时序表）。无 key → empty（零
     * 网络）；上游未就绪/失败 → empty（不抛出）。区间走 YYYY-MM-DD 线格式
     * （契约 date 形态），上游可查窗口最近一年。
     */
    public List<HotRankTrendRow> rankTrend(long userId, String thscode,
                                           LocalDate fromDate, LocalDate toDate) {
        if (thscode == null || thscode.isBlank() || fromDate == null || toDate == null) {
            return List.of();   // 契约必填参数缺失：fail-closed 空形（不触发上游）
        }
        String key = fuyaoKey(userId);
        if (key == null) {
            return List.of();   // 无 key 不触发（零网络，工单「无 key 不触发」语义）
        }
        try {
            var data = fuyao.hotStockRankTrend(key, thscode,
                    fromDate.toString(), toDate.toString());
            if (data.isEmpty()) {
                return List.of();   // 3002 未就绪：如实空（不抛出）
            }
            List<HotRankTrendRow> rows = normalizer.normalizeTrend(data.get());
            accumulateTrend(rows);
            return List.copyOf(rows);
        } catch (RuntimeException e) {
            log.info("hot rank trend fetch degraded: {}", e.getMessage());
            return List.of();
        }
    }

    /** 拉取 + 累积 + 组装（单飞临界区内执行；任何失败 → 空-map 负缓存）。 */
    private Map<String, HotListRow> fetchAndAccumulate(long userId, Board board) {
        String key = fuyaoKey(userId);
        if (key == null) {
            return Map.of();   // 无 key：负缓存占 TTL，零网络零报错
        }
        try {
            var data = switch (board) {
                case HOT -> fuyao.hotStockList(key, FuyaoClient.HotListPeriod.DAY);
                case SKYROCKET -> fuyao.skyrocketList(key, FuyaoClient.HotListPeriod.DAY);
            };
            if (data.isEmpty()) {
                return Map.of();   // 3002 未就绪：负缓存（同 TTL 至多一次）
            }
            List<HotListRow> rows = normalizer.normalizeList(data.get());
            accumulate(board, rows);
            Map<String, HotListRow> bySymbol = new LinkedHashMap<>();
            for (HotListRow row : rows) {
                bySymbol.putIfAbsent(row.thscode(), row);
            }
            return Collections.unmodifiableMap(bySymbol);
        } catch (RuntimeException e) {
            // 1003/4001 退避耗尽/网络失败/畸形响应：整体降级（负缓存整窗——不重试风暴）
            log.info("hot list fetch degraded (board={}): {}", board.wire(), e.getMessage());
            return Map.of();
        }
    }

    /** 快照累积（正缓存路径）：有排名行入表（同日重拉 upsert 覆盖不重复累积）+ 保留窗口惰性清理。 */
    private void accumulate(Board board, List<HotListRow> rows) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneId.of("Asia/Shanghai"));
        List<FuyaoHotSnapshotRepository.SnapshotInsert> inserts = new ArrayList<>();
        for (HotListRow row : rows) {
            if (row.rank() != null) {
                inserts.add(new FuyaoHotSnapshotRepository.SnapshotInsert(
                        row.thscode(), row.rank(), row.heat()));
            }
        }
        if (!inserts.isEmpty()) {
            repository.upsertBatch(today, board.wire(), inserts);
        }
        repository.deleteBefore(today.minusDays(retentionDays));
    }

    /** 走势行累积（rank 可空行跳过——表列 rank NOT NULL，无排名点不累积）。 */
    private void accumulateTrend(List<HotRankTrendRow> rows) {
        Map<LocalDate, List<FuyaoHotSnapshotRepository.SnapshotInsert>> byDate =
                new LinkedHashMap<>();
        for (HotRankTrendRow row : rows) {
            if (row.rank() != null) {
                byDate.computeIfAbsent(row.date(), d -> new ArrayList<>())
                        .add(new FuyaoHotSnapshotRepository.SnapshotInsert(
                                row.thscode(), row.rank(), null));
            }
        }
        byDate.forEach((date, inserts) -> repository.upsertBatch(date, Board.HOT.wire(), inserts));
    }

    /**
     * per-user key 链：user_secrets("fuyao") → env FUYAO_API_KEY（MarketDumpImporter
     * 同链）；无 → null（不触发拉取）。包级可覆写（测试规避进程 env 不确定性，
     * AnomalyReasonExe.fuyaoKey 先例）。
     */
    String fuyaoKey(long userId) {
        return userSecrets.plainValue(userId, PROVIDER_KEY)
                .orElseGet(() -> System.getenv(ENV_FUYAO_KEY));
    }

    /** 缓存条目（fetchedAtMs + 榜单行；empty map = 负缓存）。 */
    private record CacheEntry(long fetchedAtMs, Map<String, HotListRow> rows) {
    }

    /** 单飞 holder（per-key；synchronized(holder) 临界区内完成拉取）。 */
    private static final class Holder {

        private boolean done;
        private Map<String, HotListRow> rows = Map.of();
    }
}
