package com.cosine.stock.app.watchlist;

import com.cosine.stock.app.kline.executor.AssetTypeResolver;
import com.cosine.stock.app.kline.executor.EnrichedUpdateExe;
import com.cosine.stock.app.screener.ScreenerFields;
import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.app.screener.ScreenerRows;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.app.valuation.ValuationQueryExe;
import com.cosine.stock.client.exception.WatchlistErrors;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitSignalRow;
import com.cosine.stock.domain.indicator.LimitStreakCalculator;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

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
    private final ParquetInstrumentsRepository instruments;
    private final ScreenerMarketView marketView;
    private final ValuationQueryExe valuationQuery;

    private final AssetTypeResolver assetTypeResolver;
    private final ParquetAdjFactorRepository adjFactorRepository;
    /** M140：扩展表投影（id.field spec → display 截面）。 */
    private final com.cosine.stock.app.market.executor.ExtEvaluationContext extContext;

    public WatchlistEnrichedQryExe(WatchlistRepository repository,
                                   UserContextResolver userContext,
                                   ScreenerMarketView marketView,
                                   ValuationQueryExe valuationQuery,
            ParquetInstrumentsRepository instruments,
            AssetTypeResolver assetTypeResolver,
            ParquetAdjFactorRepository adjFactorRepository,
            com.cosine.stock.app.market.executor.ExtEvaluationContext extContext) {
        this.repository = repository;
        this.userContext = userContext;
        this.instruments = instruments;
        this.marketView = marketView;
        this.valuationQuery = valuationQuery;
        this.assetTypeResolver = assetTypeResolver;
        this.adjFactorRepository = adjFactorRepository;
        this.extContext = extContext;
    }

    /** {rows, as_of, dates, elapsed_ms}（api-contract §2.4 + 上游 dates/added_at 契约）。 */
    public Map<String, Object> enriched(String extColumns) {
        long t0 = System.nanoTime();
        List<WatchlistRepository.ItemRow> items = repository.items(userContext.currentUserId());
        List<String> symbols = items.stream()
                .map(WatchlistRepository.ItemRow::symbol)
                .toList();
        ExtProjection ext = parseExtProjection(extColumns);
        List<String> valuationRequested = ext.columns().stream()
                .filter(ScreenerFields.VALUATION_COLUMNS::contains)
                .toList();

        List<Map<String, Object>> rows = new ArrayList<>(symbols.size());
        LocalDate day = symbols.isEmpty() ? null : marketView.latestDate().orElse(null);
        if (day != null) {
            Map<String, List<StrategyBar>> windows = marketView.loadWindows(symbols, day);
            Map<String, ParquetInstrumentsRepository.InstrumentRow> instrumentBySymbol =
                    instruments.all();
            for (String symbol : symbols) {
                Map<String, Object> row = rowOf(symbol, windows.get(symbol), day);
                // M54（上游 51be43e95 自选行涨停价/跌停价列回移）：仅 stock 面
                attachLimitPrices(row, symbol, windows.get(symbol), day,
                        instrumentBySymbol.get(symbol));
                rows.add(row);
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
        // 行级 added_at / pct_since_added（上游 watchlist.py 读时现算对偶）：
        // added_at 原样透传 ISO 串；pct_since_added 以「加入日（北京日）或之前最近
        // 交易日」的前复权收盘为基准——窗口（预热回看）外的标的整列降级 null
        //（上游超窗降级同语义），无观测不造数
        Map<String, Instant> addedAtBySymbol = new LinkedHashMap<>();
        for (WatchlistRepository.ItemRow item : items) {
            addedAtBySymbol.put(item.symbol(), item.addedAt());
        }
        Map<String, List<StrategyBar>> windows = day == null ? Map.of()
                : marketView.loadWindows(symbols, day);
        for (Map<String, Object> row : rows) {
            String symbol = String.valueOf(row.get("symbol"));
            Instant addedAt = addedAtBySymbol.get(symbol);
            row.put("added_at", addedAt == null ? null : addedAt.toString());
            row.put("pct_since_added", pctSinceAdded(row, addedAt,
                    windows.get(symbol), day));
        }
        decorateValuation(rows, symbols, valuationRequested);
        // M140/M145：扩展表投影 spec 装饰（display 截面——时序分区缺失回落最新
        // 分区，snapshot 表取整表最新值；缺格 null 保留，不臆造）。M145 修：只走
        // 数值通道会把 string 字段（概念/行业）整列丢成 null——上游是 join 后
        // to_dicts 任意 dtype 直出，故数值优先、字符串回落原值。
        if (!ext.specs().isEmpty()) {
            var displaySnapshot = extContext.loadDisplay(day, ext.specs());
            for (Map<String, Object> row : rows) {
                String symbol = String.valueOf(row.get("symbol"));
                for (String key : ext.specs().keySet()) {
                    putExtValue(row, key, displaySnapshot, symbol);
                }
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rows", rows);
        body.put("as_of", day == null ? null : day.toString());
        // 按资产类型的行情日期（上游 quote_dates 契约）：本仓 enriched 为统一
        // 存储面（不按资产分面），三类同源同 as_of；无数据日 → 全 null
        Map<String, Object> dates = new LinkedHashMap<>();
        dates.put("stock", day == null ? null : day.toString());
        dates.put("etf", day == null ? null : day.toString());
        dates.put("index", day == null ? null : day.toString());
        body.put("dates", dates);
        body.put("elapsed_ms", (System.nanoTime() - t0) / 1_000_000L);
        return body;
    }

    /**
     * 加入以来涨跌幅（小数口径，与 momentum_* 一致）：当日 close / 基准 close − 1。
     * 基准 = 加入日（added_at UTC → 北京日）或之前最近一个有行情日的收盘；基准缺失
     * （无 added_at / 窗口外加入 / 当日无行情）→ null。
     */
    private static Double pctSinceAdded(Map<String, Object> row, Instant addedAt,
                                        List<StrategyBar> bars, LocalDate day) {
        if (addedAt == null || bars == null || bars.isEmpty() || day == null) {
            return null;
        }
        LocalDate addedDate = addedAt.atZone(
                MarketSessions.CN_TZ).toLocalDate();
        Double baseClose = null;
        for (StrategyBar bar : bars) {
            if (bar.date().isAfter(addedDate)) {
                break;   // 窗口按日期升序——越过加入日即无更近基准
            }
            if (Double.isFinite(bar.close()) && bar.close() > 0) {
                baseClose = bar.close();
            }
        }
        Object closeRaw = row.get("close");
        double close = closeRaw instanceof Number n ? n.doubleValue() : Double.NaN;
        if (baseClose == null || !Double.isFinite(close) || close <= 0) {
            return null;
        }
        return close / baseClose - 1.0;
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

    /**
     * M54：自选行涨跌停判定价（上游 watchlist.py 51be43e95 同键，仅股票）——
     * 与 daily 端点（M53）同一 {@link LimitStreakCalculator#signalRows} 单源 walk
     * （窗口自带 LOOKBACK 深历史，末日 prevRef 连续；ST 名称/上市日取 instruments
     * 当前档，缺行退化写侧同语义）。非 stock 面（ETF/index）不出键；stock 行
     * 键恒在、判定价不可判时 null 保留（LEFT JOIN null 行同语义）。上游只出两列
     * 判定价，信号布尔不随行（vendor watchlist 列定义即两列）。
     */
    private void attachLimitPrices(Map<String, Object> row, String symbol,
                                   List<StrategyBar> bars, LocalDate day,
                                   ParquetInstrumentsRepository.InstrumentRow instrument) {
        String thscode;
        try {
            thscode = Thscode.normalize(symbol);
        } catch (IllegalArgumentException e) {
            return;   // 非法代码：行已照出（自选为主表），判定价不适用
        }
        if (!AssetTypeResolver.STOCK.equals(assetTypeResolver.resolve(thscode))) {
            return;
        }
        row.put("limit_up_price", null);
        row.put("limit_down_price", null);
        if (bars == null || bars.size() < 2) {
            return;   // 无昨收参考 → 判定价 null 保留（不臆造）
        }
        List<KlineRow> rawRows = new ArrayList<>(bars.size());
        List<KlineRow> adjustedRows = new ArrayList<>(bars.size());
        for (StrategyBar bar : bars) {
            EnrichedRow e = bar.enriched();
            KlineRow adjusted = new KlineRow(thscode, e.date(), e.open(), e.high(),
                    e.low(), e.close(), e.volume(), e.amount());
            adjustedRows.add(adjusted);
            // 种子条件不引用 raw open——open 以 raw_close 占位（M53 同注记）
            rawRows.add(new KlineRow(thscode, e.date(), e.rawClose(), e.rawHigh(),
                    e.rawLow(), e.rawClose(), e.volume(), e.amount()));
        }
        boolean riskWarning = instrument != null
                && PriceLimits.isRiskWarningName(instrument.name());
        LocalDate listingDate = EnrichedUpdateExe.parseListingDate(
                instrument == null ? null : instrument.listingDate());
        List<LimitSignalRow> signals = LimitStreakCalculator.signalRows(
                rawRows, adjustedRows, adjFactorRepository.read(thscode),
                riskWarning, listingDate);
        for (int i = 0; i < rawRows.size(); i++) {
            if (!rawRows.get(i).date().equals(day)) {
                continue;
            }
            LimitSignalRow sig = signals.get(i);
            if (sig.limitUpPrice() != null) {
                row.put("limit_up_price", sig.limitUpPrice());
            }
            if (sig.limitDownPrice() != null) {
                row.put("limit_down_price", sig.limitDownPrice());
            }
            return;
        }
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
     * ext_columns 投影请求（M140 双通道）：bar/估值列走既有通道（ScreenerFields
     * 白名单），{@code id.field} 形态走扩展表投影 spec（输出键 {@code id__field}，
     * 上游 parse_ext_columns 同形；@盘中时点 spec 明确拒绝）。未知列/spec 一律
     * fail-closed 400（区别于 screener 缓存端点的「未知列忽略」——本端点
     * ext_columns 是显式投影请求，拼错列名应报错而非静默空列）。
     */
    private record ExtProjection(List<String> columns,
                                 Map<String, com.cosine.stock.app.market.executor.ExtColumns.Target> specs) {
    }

    private ExtProjection parseExtProjection(String extColumns) {
        if (extColumns == null || extColumns.isBlank()) {
            return new ExtProjection(List.of(), Map.of());
        }
        List<String> columns = new ArrayList<>();
        Map<String, com.cosine.stock.app.market.executor.ExtColumns.Target> specs =
                new LinkedHashMap<>();
        for (String raw : extColumns.split(",")) {
            String column = raw.trim();
            if (column.isEmpty()) {
                continue;
            }
            if (column.indexOf('.') > 0) {
                com.cosine.stock.app.market.executor.ExtColumns.DisplaySpec spec =
                        com.cosine.stock.app.market.executor.ExtColumns.parseDisplaySpec(column);
                if (!extContext.specExists(spec.configId(), spec.field())) {
                    throw WatchlistErrors.extColumnUnknown(column);
                }
                specs.put(com.cosine.stock.app.market.executor.ExtColumns.displayKey(
                        spec.configId(), spec.field()),
                        new com.cosine.stock.app.market.executor.ExtColumns.Target(
                                spec.configId(), spec.field()));
                continue;
            }
            if (!ScreenerFields.supported(column)) {
                throw WatchlistErrors.extColumnUnknown(column);
            }
            if (!columns.contains(column)) {
                columns.add(column);
            }
        }
        return new ExtProjection(List.copyOf(columns), Map.copyOf(specs));
    }

    /**
     * 扩展投影单格落行（M145）：数值通道优先（字符串数字也折成数值，与条件
     * 求值口径一致），非数值回落原值——string 字段（概念/行业）上游 join 后
     * {@code to_dicts} 原样透出，本仓此前只读数值通道把它们整列丢成 null。
     * 缺格/空白串落 null 但键恒在（列存在性稳定，前端据键判有无）。
     */
    static void putExtValue(Map<String, Object> row, String key,
                            com.cosine.stock.app.market.executor.ExtEvaluationContext.ExtSnapshot snapshot,
                            String symbol) {
        double numeric = snapshot.value(symbol, key);
        if (!Double.isNaN(numeric)) {
            row.put(key, numeric);
            return;
        }
        Object raw = snapshot.rawValue(symbol, key);
        row.put(key, raw == null || String.valueOf(raw).isBlank() ? null : raw);
    }
}
