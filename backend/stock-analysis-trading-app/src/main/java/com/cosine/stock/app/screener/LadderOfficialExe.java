package com.cosine.stock.app.screener;

import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.market.LadderDayRow;
import com.cosine.stock.domain.market.LimitBreakPoolEntry;
import com.cosine.stock.domain.market.LimitUpPoolEntry;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoAuctionNormalizer;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoLadderNormalizer;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoLimitBreakPoolNormalizer;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoLimitUpPoolNormalizer;
import com.cosine.stock.infrastructure.provider.fuyao.PageSize;
import com.cosine.stock.infrastructure.provider.fuyao.TsMillis;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 涨停官方口径取数（票 M3-02）：fuyao 涨停池/炸板池/连板天梯 + 竞价快照，
 * 短 TTL 缓存（盘中重复刷天梯不打爆上游）。
 *
 * <p>密钥边界（票18 §9.7-C 沿用）：只走 SYSTEM 链（env FUYAO_API_KEY →
 * sys_data_source_pool），<b>绝不读取用户密钥</b>；无 key 时短路返回 empty
 * （官方口径缺失 → 调用方回退本地推导并标注，缺口不静默）。
 *
 * <p>竞价落定窗口语义（§10.10/endpoints-auction.md）：09:25 落定 → final 优先、
 * live 兜底；两者皆缺 → empty（调用方 sealed_* 缺省 null 降级声明）。窗口外不取
 * 竞价（连续时段官方池为权威口径源）。data.timestamp = 数据就绪时间（仅作
 * sealed_age 新鲜度依据，不造行情时间，§12.11）。
 */
@Component
public class LadderOfficialExe {

    static final String ENV_FUYAO_KEY = "FUYAO_API_KEY";

    /** fuyao 池端点单页上限（契约 size 1–200）。 */
    static final int POOL_PAGE_SIZE = 200;

    private static final Logger log = LoggerFactory.getLogger(LadderOfficialExe.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final FuyaoClient fuyao;
    private final SystemDataSourceKeys systemKeys;
    private final Clock clock;
    private final long cacheTtlMs;
    private final int maxPages;
    private final LocalTime auctionStart;
    private final LocalTime auctionEnd;
    /** M155：竞价评估窗系统级偏好（SYSTEM 层可配，改即生效；部署缺省兜底）。 */
    private final com.cosine.stock.app.setting.executor.AuctionWindowPrefExe auctionWindowPref;
    /** 竞价批量上限 100/批（超出 code=1003）× 批数保险。 */
    private final int auctionBatches;

    private final FuyaoLimitUpPoolNormalizer upNormalizer = new FuyaoLimitUpPoolNormalizer();
    private final FuyaoLimitBreakPoolNormalizer breakNormalizer = new FuyaoLimitBreakPoolNormalizer();
    private final FuyaoLadderNormalizer ladderNormalizer = new FuyaoLadderNormalizer();
    private final FuyaoAuctionNormalizer auctionNormalizer = new FuyaoAuctionNormalizer();

    private final Object lock = new Object();
    private CacheEntry poolsCache;
    private CacheEntry auctionCache;

    public LadderOfficialExe(FuyaoClient fuyao,
                             SystemDataSourceKeys systemKeys,
                             Clock clock,
                             @Value("${app.screener.ladder.official-cache-ttl-sec:20}") long cacheTtlSec,
                             @Value("${app.screener.ladder.official-max-pages:25}") int maxPages,
                             @Value("${app.screener.ladder.auction-window-start:09:15}") String auctionStart,
                             @Value("${app.screener.ladder.auction-window-end:09:30}") String auctionEnd,
                             com.cosine.stock.app.setting.executor.AuctionWindowPrefExe auctionWindowPref) {
        this.fuyao = fuyao;
        this.systemKeys = systemKeys;
        this.clock = clock;
        this.cacheTtlMs = Duration.ofSeconds(Math.max(1, cacheTtlSec)).toMillis();
        this.maxPages = Math.max(1, maxPages);
        this.auctionStart = LocalTime.parse(auctionStart, DateTimeFormatter.ofPattern("HH:mm"));
        this.auctionEnd = LocalTime.parse(auctionEnd, DateTimeFormatter.ofPattern("HH:mm"));
        this.auctionBatches = 5;
        this.auctionWindowPref = auctionWindowPref;
    }

    /** 官方口径一次取数的结果（三族 + 数据就绪时间戳）；ladder 可为 null（容错缺失）。 */
    public record OfficialPools(LocalDate asOf,
                                List<LimitUpPoolEntry> limitUps,
                                List<LimitBreakPoolEntry> breaks,
                                Map<String, Integer> ladderBoards,
                                Long dataTimestampMs) {

        /** 池有数据（官方口径成立；空池是合法官方答案，与取数失败区分）。 */
        public boolean hasPoolData() {
            return !limitUps.isEmpty() || !breaks.isEmpty();
        }
    }

    /**
     * 涨停池/炸板池/天梯三族（TTL 缓存，键 = asOf）。任何失败（网络/凭证/限流/
     * 3002 未就绪）→ empty 且同样负缓存整个 TTL（保护上游，缺口由调用方回退本地
     * 标注）；成功（含空池）→ 缓存并返回。全程持锁：并发首刷去重（不击穿），
     * 后到者直接吃缓存。
     */
    public Optional<OfficialPools> pools(LocalDate asOf) {
        synchronized (lock) {
            Optional<OfficialPools> hit = hitCache(poolsCache, asOf);
            if (hit != null) {
                return hit;
            }
            Optional<OfficialPools> fetched = fetchPools(asOf);
            poolsCache = new CacheEntry(asOf, clock.millis(), fetched);
            return fetched;
        }
    }

    /**
     * 竞价快照（TTL 缓存，键 = asOf + 候选集指纹）：final 优先、live 兜底
     * （09:25 落定窗口语义）；两者皆缺/窗口外 → empty。批量 ≤100/批（上限保险
     * 5 批 = 500 只）。全程持锁（同 pools，并发首刷去重）。
     */
    public Optional<List<AuctionQuote>> auction(LocalDate asOf, List<String> thscodes) {
        if (!auctionWindowActive(asOf) || thscodes.isEmpty()) {
            return Optional.empty();
        }
        synchronized (lock) {
            Object key = cacheKey(asOf, thscodes);
            Optional<List<AuctionQuote>> hit = hitCache(auctionCache, key);
            if (hit != null) {
                return hit;
            }
            Optional<List<AuctionQuote>> fetched = fetchAuction(thscodes);
            auctionCache = new CacheEntry(key, clock.millis(), fetched);
            return fetched;
        }
    }

    /** 竞价缓存键：asOf + 候选代码集指纹（调用方代码集不同不共享缓存）。 */
    private static Object cacheKey(LocalDate asOf, List<String> thscodes) {
        return asOf + "|" + Integer.hashCode(thscodes.hashCode());
    }

    /** TTL 缓存命中 → 值；未命中 → null（与「命中但 empty」区分）。调用方须持锁。 */
    @SuppressWarnings("unchecked")
    private <T> Optional<T> hitCache(CacheEntry entry, Object key) {
        if (entry != null && entry.key().equals(key)
                && clock.millis() - entry.fetchedAtMs() < cacheTtlMs) {
            return (Optional<T>) entry.value();
        }
        return null;
    }

    /**
     * 竞价窗口判定：asOf = 上海时区今日 且 本地时刻 ∈ [start, end)。
     * M155 起窗口启停/起止系统级可配（{@code auction-strategy-window} 偏好，
     * SYSTEM 层改即生效；读取失败/非法值 fail-safe 回退部署缺省
     * {@code auctionStart}/{@code auctionEnd}）——配置关闭 = 竞价轮不评估。
     */
    public boolean auctionWindowActive(LocalDate asOf) {
        LocalDate today = LocalDate.now(clock.withZone(SHANGHAI));
        if (!today.equals(asOf)) {
            return false;
        }
        com.cosine.stock.app.setting.executor.AuctionWindowPrefExe.Window window =
                auctionWindowPref.effective();
        if (!window.enabled()) {
            return false;
        }
        LocalTime now = LocalTime.now(clock.withZone(SHANGHAI));
        return !now.isBefore(window.start()) && now.isBefore(window.end());
    }

    // ------------------------------------------------------------------

    private Optional<OfficialPools> fetchPools(LocalDate asOf) {
        String key = fuyaoKey();
        if (key == null) {
            return Optional.empty();    // 无 SYSTEM 密钥：官方口径不可用（不报错不刷日志风暴）
        }
        try {
            TsMillis dateMs = new TsMillis(shanghaiMidnightMs(asOf));
            PoolFetch<LimitUpPoolEntry> ups =
                    fetchPool(key, dateMs, upNormalizer::normalize, fuyao::limitUpPool);
            PoolFetch<LimitBreakPoolEntry> breaks =
                    fetchPool(key, dateMs, breakNormalizer::normalize, fuyao::limitBreakPool);
            Map<String, Integer> ladderBoards = fetchLadderBoards(key, asOf);
            return Optional.of(new OfficialPools(asOf, ups.rows(), breaks.rows(),
                    ladderBoards, ups.timestampMs() != null ? ups.timestampMs() : breaks.timestampMs()));
        } catch (RuntimeException e) {
            // 3002 未就绪 / 网络失败 / 限流耗尽：官方口径缺席（调用方本地回退，不静默冒充）
            log.info("official ladder pools unavailable for {}: {}", asOf, e.getMessage());
            return Optional.empty();
        }
    }

    private record PoolFetch<T>(List<T> rows, Long timestampMs) {
    }

    @FunctionalInterface
    private interface PoolCall<T> {
        Optional<JsonNode> call(String key, TsMillis dateMs,
                                                               PageSize page);
    }

    /**
     * 单池全分页拉取（page/size 模型；短页/pagination.total/maxPages 收敛）。
     * 任一页 3002 未就绪 → 整体按未就绪处理（抛出 → 全量回退，不出半套官方口径）。
     */
    private <T> PoolFetch<T> fetchPool(String key, TsMillis dateMs,
                                       Function<JsonNode, List<T>> normalize,
                                       PoolCall<T> call) {
        List<T> rows = new ArrayList<>();
        Long timestamp = null;
        for (int page = 1; page <= maxPages; page++) {
            var data = call.call(key, dateMs, new PageSize(page, POOL_PAGE_SIZE));
            if (data.isEmpty()) {
                throw new IllegalStateException("pool not ready (3002 semantics) at page " + page);
            }
            var node = data.get();
            if (timestamp == null && node.hasNonNull("timestamp")) {
                timestamp = node.get("timestamp").asLong();
            }
            List<T> items = normalize.apply(node);
            rows.addAll(items);
            long total = node.path("pagination").path("total").asLong(rows.size());
            if (items.size() < POOL_PAGE_SIZE || rows.size() >= total) {
                break;
            }
        }
        return new PoolFetch<>(rows, timestamp);
    }

    /** 天梯矩阵（可选族）：失败容错（返回空 map，不影响池口径成立）。 */
    private Map<String, Integer> fetchLadderBoards(String key, LocalDate asOf) {
        try {
            var data = fuyao.limitUpLadder(key);
            if (data.isEmpty()) {
                return Map.of();
            }
            List<LadderDayRow> days = ladderNormalizer.normalize(data.get());
            if (days.isEmpty()) {
                return Map.of();
            }
            // asOf 当日行优先，否则取矩阵日期最大一行（不信任 item[] 排列方向）
            LadderDayRow target = days.stream()
                    .filter(d -> asOf.toString().equals(d.date()))
                    .findFirst()
                    .orElseGet(() -> days.stream()
                            .max(Comparator.comparing(LadderDayRow::date))
                            .orElseThrow());
            Map<String, Integer> boards = new HashMap<>();
            for (LadderDayRow.LadderBoardStock s : target.allStocks()) {
                if (s.boardNum() != null) {
                    boards.putIfAbsent(s.thscode(), s.boardNum());
                }
            }
            return boards;
        } catch (RuntimeException e) {
            log.debug("official ladder matrix unavailable: {}", e.getMessage());
            return Map.of();
        }
    }

    private Optional<List<AuctionQuote>> fetchAuction(List<String> thscodes) {
        String key = fuyaoKey();
        if (key == null) {
            return Optional.empty();
        }
        try {
            // final 优先（09:25 落定），3002/未就绪 → live 兜底（竞价实时）；皆缺 → empty
            Optional<List<AuctionQuote>> finals = fetchAuctionStage(key, thscodes,
                    FuyaoClient.AuctionStage.FINAL);
            if (finals.isPresent() && !finals.get().isEmpty()) {
                return finals;
            }
            Optional<List<AuctionQuote>> live = fetchAuctionStage(key, thscodes,
                    FuyaoClient.AuctionStage.LIVE);
            if (live.isPresent() && !live.get().isEmpty()) {
                return live;
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            log.info("auction snapshot unavailable: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<List<AuctionQuote>> fetchAuctionStage(String key, List<String> thscodes,
                                                           FuyaoClient.AuctionStage stage) {
        List<AuctionQuote> rows = new ArrayList<>();
        for (int i = 0; i < thscodes.size(); i += 100) {
            if (i >= 100 * auctionBatches) {
                break;  // 批数保险（500 只），超出部分下一 TTL 轮再取
            }
            List<String> batch = thscodes.subList(i, Math.min(i + 100, thscodes.size()));
            var data = fuyao.auctionSnapshot(key, batch, stage);
            if (data.isEmpty()) {
                return Optional.empty();    // 3002 未就绪：该阶段不可用
            }
            rows.addAll(auctionNormalizer.normalize(data.get()));
        }
        return Optional.of(rows);
    }

    /** SYSTEM 链（票18）：env 优先 → 凭证池兜底；无用户密钥层。 */
    String fuyaoKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(ENV_FUYAO_KEY),
                () -> systemKeys.plainValue("fuyao"));
    }

    /** 上海时区零点毫秒戳（endpoints-special-data.md date_ms 口径）。 */
    static long shanghaiMidnightMs(LocalDate date) {
        return date.atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
    }

    private record CacheEntry(Object key, long fetchedAtMs, Optional<?> value) {
    }
}
