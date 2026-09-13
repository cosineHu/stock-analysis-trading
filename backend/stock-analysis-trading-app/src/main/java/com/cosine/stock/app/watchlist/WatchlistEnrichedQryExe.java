package com.cosine.stock.app.watchlist;

import com.cosine.stock.app.screener.ScreenerFields;
import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.app.screener.ScreenerRows;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.app.valuation.ValuationQueryExe;
import com.cosine.stock.client.exception.WatchlistErrors;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * GET /api/watchlist/enriched（票 M3-01）：自选股带指标列的行——复用 M2
 * enriched 行读取路径（{@link ScreenerMarketView} 单一构造路径：enriched 15 列 →
 * 前复权视图 → 双族指标 → {@link StrategyBar}，与票06 golden/票07 screener 同源）：
 *
 * <ul>
 *   <li>as_of = enriched 最新交易日（无任何落盘 → null）；elapsed_ms 同 screener
 *       计量口径；<b>自选为空 / 无 enriched 数据 → 空 rows 不报错</b>（TSP 同语义）；</li>
 *   <li><b>以自选为主表</b>：每个自选标的一行（列表序 = sort 升序，新加在前）；
 *       当日停牌/缺口/不在 enriched 里的标的照出行、指标列 null（TSP LEFT JOIN
 *       「前端渲染 —」同语义）；</li>
 *   <li>行形状 = {@link ScreenerRows#row}（symbol/date/name + bar 列全量，null
 *       保留不补零）；ext_columns 为白名单守卫通道：未知列 fail-closed 400，
 *       bar 列已在行内天然满足，估值维度列（票 M2-08）按请求附加（无观测 null）。</li>
 * </ul>
 */
@Component
public class WatchlistEnrichedQryExe {

    private final WatchlistRepository repository;
    private final UserContextResolver userContext;
    private final com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository instruments;
    private final ScreenerMarketView marketView;
    private final ValuationQueryExe valuationQuery;

    public WatchlistEnrichedQryExe(WatchlistRepository repository,
                                   UserContextResolver userContext,
                                   ScreenerMarketView marketView,
                                   ValuationQueryExe valuationQuery,
            com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository instruments) {
        this.repository = repository;
        this.userContext = userContext;
        this.instruments = instruments;
        this.marketView = marketView;
        this.valuationQuery = valuationQuery;
    }

    /** {rows, as_of, elapsed_ms}（api-contract §2.4）。 */
    public Map<String, Object> enriched(String extColumns) {
        long t0 = System.nanoTime();
        List<String> symbols = repository.items(userContext.currentUserId()).stream()
                .map(WatchlistRepository.ItemRow::symbol)
                .toList();
        List<String> ext = parseExtColumns(extColumns);
        List<String> valuationRequested = ext.stream()
                .filter(ScreenerFields.VALUATION_COLUMNS::contains)
                .toList();

        List<Map<String, Object>> rows = new ArrayList<>(symbols.size());
        LocalDate day = symbols.isEmpty() ? null : marketView.latestDate().orElse(null);
        if (day != null) {
            Map<String, List<StrategyBar>> windows = marketView.loadWindows(symbols, day);
            for (String symbol : symbols) {
                rows.add(rowOf(symbol, windows.get(symbol), day));
            }
        } else {
            for (String symbol : symbols) {
                rows.add(emptyRow(symbol));
            }
        }
        // 名称面（用户反馈 2026-09-13：web 自选行 name 恒 null）：instruments 真名
        // 覆盖 ScreenerRows 的 symbol 兜底；缺位保留 null（不臆造）
        Map<String, String> names = instruments.namesBySymbol(symbols);
        for (Map<String, Object> row : rows) {
            String real = names.get(String.valueOf(row.get("symbol")));
            if (real != null && !real.isBlank()) {
                row.put("name", real);
            }
        }
        decorateValuation(rows, symbols, valuationRequested);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rows", rows);
        body.put("as_of", day == null ? null : day.toString());
        body.put("elapsed_ms", (System.nanoTime() - t0) / 1_000_000L);
        return body;
    }

    /** as-of 日行：窗口末日对齐 as_of → screener 同源行形；否则空行（null 保留）。 */
    private static Map<String, Object> rowOf(String symbol, List<StrategyBar> bars,
                                             LocalDate day) {
        if (bars == null || bars.isEmpty()) {
            return emptyRow(symbol);
        }
        StrategyWindow window = ScreenerMarketView.prefixWindow(symbol, bars, day);
        if (window.isEmpty() || !window.latest().date().equals(day)) {
            return emptyRow(symbol);
        }
        return ScreenerRows.row(symbol, window.latest());
    }

    /** 无 enriched 行的占位行（同键 null 投影——自选为主表，TSP LEFT JOIN 同语义）。 */
    private static Map<String, Object> emptyRow(String symbol) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", symbol);
        row.put("date", null);
        row.put("name", null);
        for (String column : ScreenerFields.barColumns()) {
            row.put(column, null);
        }
        return row;
    }

    /** 请求的估值列装饰（票 M2-08 同源；无观测 null 保留，不臆造分位）。 */
    private void decorateValuation(List<Map<String, Object>> rows, List<String> symbols,
                                   List<String> valuationColumns) {
        if (valuationColumns.isEmpty()) {
            return;
        }
        Map<String, ValuationQueryExe.ValuationView> views = valuationQuery.views(symbols);
        for (Map<String, Object> row : rows) {
            ValuationQueryExe.ValuationView view = views.get(row.get("symbol"));
            for (String column : valuationColumns) {
                Double value = view == null ? null : view.column(column);
                row.put(column, value);
            }
        }
    }

    /**
     * ext_columns 白名单守卫（barColumns 语义）：未知列 fail-closed 400
     * （区别于 screener 缓存端点的「未知列忽略」——本端点 ext_columns 是显式
     * 投影请求，拼错列名应报错而非静默空列）。
     */
    private static List<String> parseExtColumns(String extColumns) {
        if (extColumns == null || extColumns.isBlank()) {
            return List.of();
        }
        List<String> columns = new ArrayList<>();
        for (String raw : extColumns.split(",")) {
            String column = raw.trim();
            if (column.isEmpty()) {
                continue;
            }
            if (!ScreenerFields.supported(column)) {
                throw WatchlistErrors.extColumnUnknown(column);
            }
            if (!columns.contains(column)) {
                columns.add(column);
            }
        }
        return columns;
    }
}
