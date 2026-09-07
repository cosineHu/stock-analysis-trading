package com.cosine.stock.app.watchlist;

import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    public WatchlistQuoteQryExe(WatchlistRepository repository, UserContextResolver userContext,
                                SnapshotCache snapshotCache) {
        this.repository = repository;
        this.userContext = userContext;
        this.snapshotCache = snapshotCache;
    }

    /** 契约形状的 quotes 列表（自选序，缓存命中子集；空集 = 无数据不报错）。 */
    public List<Map<String, Object>> quotes() {
        List<String> symbols = repository.items(userContext.currentUserId()).stream()
                .map(WatchlistRepository.ItemRow::symbol)
                .toList();
        if (symbols.isEmpty() || snapshotCache.size() == 0) {
            return List.of();
        }
        Map<String, SnapshotQuote> bySymbol = new HashMap<>();
        snapshotCache.values().forEach(q -> bySymbol.put(q.symbol(), q));
        List<Map<String, Object>> quotes = new ArrayList<>(symbols.size());
        for (String symbol : symbols) {
            SnapshotQuote quote = bySymbol.get(symbol);
            if (quote != null) {
                quotes.add(shape(quote));
            }
        }
        return quotes;
    }

    /** Quote 契约形状（§2.4；缺源字段 null 不补零）。 */
    static Map<String, Object> shape(SnapshotQuote quote) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", quote.symbol());
        row.put("name", quote.name());
        row.put("price", quote.lastPrice());
        row.put("pct", quote.changePct());
        row.put("close", quote.prevClose());
        row.put("change_pct", quote.changePct());
        return row;
    }
}
