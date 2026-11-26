package com.cosine.stock.app.watchlist;

import com.cosine.stock.app.common.TtlMemo;
import com.cosine.stock.app.realtime.QuoteSurfaceState;
import com.cosine.stock.app.realtime.executor.QuoteFreshness;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * GET /api/watchlist/quotes（票 M3-01）：自选实时报价——从既有行情快照缓存
 * （票12 {@link SnapshotCache}，全局轮询单例共享读）供数，<b>不新拉上游</b>：
 *
 * <ul>
 *   <li>输出按自选列表序排列，仅含缓存命中的标的（未入轮询池/无缓存的标的
 *       不出 Quote——TSP fetch_quotes 未返回的行前端自然缺列同语义）；</li>
 *   <li>契约 Quote 键 price/pct/close/change_pct + name：price=last_price、
 *       pct=change_pct、close=prev_close（昨收）；<b>缺源字段 null 不补零</b>
 *       （ADR-0003：NaN≡null，不臆造行情）；</li>
 *   <li>空自选 / 无缓存（盘外、轮询未启）→ 空集 200，不报错。</li>
 * </ul>
 */
@Component
public class WatchlistQuoteQryExe {

    private final WatchlistRepository repository;
    private final UserContextResolver userContext;
    private final SnapshotCache snapshotCache;
    private final ParquetEnrichedRepository enrichedRepository;
    private final Clock clock;
    /** M148：行级新鲜度判定的实时面状态（enabled/interval/交易日探针）。 */
    private final QuoteSurfaceState surface;
    private final TtlMemo.Keyed<String, Optional<List<EnrichedRow>>> dailyMemo;

    public WatchlistQuoteQryExe(WatchlistRepository repository, UserContextResolver userContext,
                                SnapshotCache snapshotCache,
                                ParquetEnrichedRepository enrichedRepository,
                                Clock clock, QuoteSurfaceState surface) {
        this.repository = repository;
        this.userContext = userContext;
        this.snapshotCache = snapshotCache;
        this.enrichedRepository = enrichedRepository;
        this.clock = clock;
        this.surface = surface;
        // 日线兜底快照 60s TTL（15s 轮询面降读压；日线低频更新）
        this.dailyMemo = new TtlMemo.Keyed<>(60_000L, clock);
    }

    /** 契约形状的 quotes 列表（自选序，缓存命中子集；空集 = 无数据不报错）。 */
    public List<Map<String, Object>> quotes() {
        List<String> symbols = repository.items(userContext.currentUserId()).stream()
                .map(WatchlistRepository.ItemRow::symbol)
                .toList();
        if (symbols.isEmpty()) {
            return List.of();
        }
        // 注意：快照缓存为空（实时关/无权限）不再早退——日线兜底仍出报价
        Map<String, SnapshotQuote> bySymbol = new HashMap<>();
        snapshotCache.values().forEach(q -> bySymbol.put(q.symbol(), q));
        // M148：单请求一个判定器（checked_at/max_age 同轮一致）
        QuoteFreshness freshness = QuoteFreshness.at(clock, surface.trading(),
                surface.enabled(), surface.intervalSec());
        List<Map<String, Object>> quotes = new ArrayList<>(symbols.size());
        for (String symbol : symbols) {
            SnapshotQuote quote = bySymbol.get(symbol);
            if (quote != null) {
                quotes.add(shape(quote, freshness));
                continue;
            }
            // 日线兜底（用户反馈 2026-09-13：/m/ 自选卡无股价）：实时快照缺失
            // 时回退 enriched 日线口径（最新前复权收/前日收/涨跌/量额），不补零
            var daily = dailyMemo.get(symbol, k -> Optional.ofNullable(loadDaily(symbol)));
            daily.ifPresent(rows -> quotes.add(dailyShape(symbol, rows, freshness)));
        }
        return quotes;
    }

    /** 最近两根 enriched 行 → 日线口径报价（不足两根/无行 = null 不造数）。 */
    private List<EnrichedRow> loadDaily(String thscode) {
        List<EnrichedRow> rows =
                enrichedRepository.readDaily(thscode, 2);
        return rows.isEmpty() ? null : rows;
    }

    /** 日线口径报价形状：price=最新前复权收 / close=前日收 / pct=涨跌百分数。 */
    static Map<String, Object> dailyShape(String symbol,
            List<EnrichedRow> rows, QuoteFreshness freshness) {
        var last = rows.get(rows.size() - 1);
        Double prevClose = rows.size() >= 2 ? rows.get(rows.size() - 2).close() : null;
        Double changePct = prevClose != null && prevClose != 0
                ? Math.round((last.close() - prevClose) / prevClose * 1_000_000.0) / 10000.0
                : null;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", symbol);
        row.put("name", null);
        row.put("price", last.close());
        row.put("pct", changePct);
        row.put("close", prevClose);
        row.put("change_pct", changePct);
        row.put("source", "daily");
        // 日K补齐 = 历史面（上游 prepared_daily 同判：即使日期是今天也不是实时行情）
        row.put("quote_freshness", freshness.describe(
                last.date() == null ? null : last.date().toString(), null, last.close(), true));
        return row;
    }

    /** Quote 契约形状（§2.4；缺源字段 null 不补零）。 */
    static Map<String, Object> shape(SnapshotQuote quote, QuoteFreshness freshness) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", quote.symbol());
        row.put("name", quote.name());
        row.put("price", quote.lastPrice());
        row.put("pct", quote.changePct());
        row.put("close", quote.prevClose());
        row.put("change_pct", quote.changePct());
        row.put("quote_freshness", freshness.describe(null, quote.epochMillis(),
                quote.lastPrice(), false));
        return row;
    }
}
