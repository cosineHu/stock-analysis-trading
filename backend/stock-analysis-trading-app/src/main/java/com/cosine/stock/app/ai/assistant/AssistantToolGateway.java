package com.cosine.stock.app.ai.assistant;

import com.cosine.stock.app.backtest.BacktestRunsExe;
import com.cosine.stock.app.data.executor.DataStatusQryExe;
import com.cosine.stock.app.factor.FactorPanelLoader;
import com.cosine.stock.app.analysis.StockLevelsQryExe;
import com.cosine.stock.app.kline.executor.KlineDailyQryExe;
import com.cosine.stock.app.market.executor.IndexQuoteQryExe;
import com.cosine.stock.app.market.executor.OverviewQryExe;
import com.cosine.stock.app.market.executor.SectorRotationExe;
import com.cosine.stock.app.monitor.AbnormalViewExe;
import com.cosine.stock.app.monitor.LotExe;
import com.cosine.stock.app.pipeline.PipelineJobRunner;
import com.cosine.stock.app.realtime.executor.MinuteKlineQryExe;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.regime.RegimeBuilderExe;
import com.cosine.stock.app.realtime.executor.SnapshotFetchExe;
import com.cosine.stock.app.screener.ScreenerHitEvalExe;
import com.cosine.stock.app.screener.ScreenerRunExe;
import com.cosine.stock.app.research.ResearchArtifactStore;
import com.cosine.stock.app.strategy.StrategyLibrary;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.app.watchlist.WatchlistExe;
import com.cosine.stock.app.watchlist.WatchlistQuoteQryExe;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * AI 助手工具实现（TSP {@code app/custom/assistant/tools.py} 的 {@code _LOCAL_TOOLS} 对偶）。
 *
 * <p>全部工具都是**已有 app 层 Exe 的薄封装**——查询与计算逻辑不在本类重复实现，
 * 避免「助手看到的数据」与「页面看到的数据」出现两套口径。
 *
 * <p><b>护栏与上下文接线照抄 {@code ResearchTools}</b>（M6 已固化的同一套坑）：
 * <ul>
 *   <li>{@link #guarded} 用虚拟线程执行 + 超时 join：工具内部是阻塞 IO，必须能在
 *       单工具超时后放弃；异常/超时降级为错误文本回给模型（不中断整轮对话）。</li>
 *   <li>{@link #withOwner} 桥接 SecurityContext：工具跑在虚拟线程上，
 *       而 {@link UserContextResolver} 只读 ThreadLocal，不桥接会直接抛
 *       {@code IllegalStateException}。</li>
 *   <li>结果序列化后按 UTF-8 字节截断，防上下文爆炸。</li>
 * </ul>
 *
 * <p>每实例固化属主 userId（在请求线程解析后传入）——虚拟线程不继承 SecurityContext。
 */
public class AssistantToolGateway {

    private static final Logger log = LoggerFactory.getLogger(AssistantToolGateway.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单工具超时（秒）；工具内都是本地查询，超过这个量级说明数据面有问题。 */
    private static final long TOOL_TIMEOUT_SECONDS = 30;
    private static final int MAX_RESULT_BYTES = 32 * 1024;

    private static final Pattern SYMBOL_RE = Pattern.compile("^[0-9A-Za-z]{2,12}(\\.[A-Za-z]{2,4})?$");
    private static final Pattern SIGNAL_ID_RE = Pattern.compile("^[a-z0-9_]{1,40}$");

    private final String ownerUsername;
    private final long ownerUserId;
    private final DataProperties dataProperties;

    private final SnapshotCache snapshotCache;
    private final SnapshotFetchExe snapshotFetchExe;
    private final KlineDailyQryExe klineDailyQryExe;
    private final OverviewQryExe overviewQryExe;
    private final IndexQuoteQryExe indexQuoteQryExe;
    private final WatchlistQuoteQryExe watchlistQuoteQryExe;
    private final WatchlistExe watchlistExe;
    private final AbnormalViewExe abnormalViewExe;
    private final LotExe lotExe;
    private final ScreenerRunExe screenerRunExe;
    private final FactorPanelLoader factorPanelLoader;
    private final DataStatusQryExe dataStatusQryExe;
    private final PipelineJobRunner pipelineJobRunner;
    private final RegimeBuilderExe regimeBuilderExe;
    private final StrategyLibrary strategyLibrary;
    private final ResearchArtifactStore artifactStore;
    private final BacktestRunsExe backtestRunsExe;
    private final ScreenerHitEvalExe hitEvalExe;
    /** M56 附图数据面：分时会话（get_stock_quote 单标的附当日分时小图）。 */
    private final MinuteKlineQryExe minuteKlineQryExe;
    /** M56 附图名称面：instruments 真名（缺位省键，vendor 图头 name 缺省渲染空）。 */
    private final ParquetInstrumentsRepository instruments;
    /** M58 二次扩容：个股关键价位（get_stock_analysis）/板块轮动/数据任务状态。 */
    private final StockLevelsQryExe stockLevelsQryExe;
    private final SectorRotationExe sectorRotationExe;
    private final PipelineJobStore jobStore;

    /**
     * 超时 join 的载体：工具调用本身阻塞，虚拟线程轻量可 per-task 新建；
     * 实例随会话结束被回收，无驻留线程（同 {@code ResearchTools} 的取舍）。
     */
    private final ExecutorService guardExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("assistant-tool-", 0).factory());

    public AssistantToolGateway(String ownerUsername, long ownerUserId, DataProperties dataProperties,
                                SnapshotCache snapshotCache, SnapshotFetchExe snapshotFetchExe,
                                KlineDailyQryExe klineDailyQryExe, OverviewQryExe overviewQryExe,
                                IndexQuoteQryExe indexQuoteQryExe,
                                WatchlistQuoteQryExe watchlistQuoteQryExe, WatchlistExe watchlistExe,
                                AbnormalViewExe abnormalViewExe, LotExe lotExe,
                                ScreenerRunExe screenerRunExe, FactorPanelLoader factorPanelLoader,
                                DataStatusQryExe dataStatusQryExe, PipelineJobRunner pipelineJobRunner,
                                RegimeBuilderExe regimeBuilderExe, StrategyLibrary strategyLibrary,
                                ResearchArtifactStore artifactStore, BacktestRunsExe backtestRunsExe,
                                ScreenerHitEvalExe hitEvalExe,
                                MinuteKlineQryExe minuteKlineQryExe,
                                ParquetInstrumentsRepository instruments,
                                StockLevelsQryExe stockLevelsQryExe,
                                SectorRotationExe sectorRotationExe,
                                PipelineJobStore jobStore) {
        this.ownerUsername = ownerUsername;
        this.ownerUserId = ownerUserId;
        this.dataProperties = dataProperties;
        this.snapshotCache = snapshotCache;
        this.snapshotFetchExe = snapshotFetchExe;
        this.klineDailyQryExe = klineDailyQryExe;
        this.overviewQryExe = overviewQryExe;
        this.indexQuoteQryExe = indexQuoteQryExe;
        this.watchlistQuoteQryExe = watchlistQuoteQryExe;
        this.watchlistExe = watchlistExe;
        this.abnormalViewExe = abnormalViewExe;
        this.lotExe = lotExe;
        this.screenerRunExe = screenerRunExe;
        this.factorPanelLoader = factorPanelLoader;
        this.dataStatusQryExe = dataStatusQryExe;
        this.pipelineJobRunner = pipelineJobRunner;
        this.regimeBuilderExe = regimeBuilderExe;
        this.strategyLibrary = strategyLibrary;
        this.artifactStore = artifactStore;
        this.backtestRunsExe = backtestRunsExe;
        this.hitEvalExe = hitEvalExe;
        this.minuteKlineQryExe = minuteKlineQryExe;
        this.instruments = instruments;
        this.stockLevelsQryExe = stockLevelsQryExe;
        this.sectorRotationExe = sectorRotationExe;
        this.jobStore = jobStore;
    }

    /**
     * 执行一次工具调用。
     *
     * <p>返回形状统一为 {@code {ok, summary, result}} 或 {@code {ok:false, error}}——
     * 模型看到的是这个，前端足迹卡看到的 summary 也来自它。
     */
    public Map<String, Object> execute(String name, Map<String, Object> args) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        Map<String, Object> outcome = guarded(name, () -> dispatch(name, safeArgs));
        Map<String, Object> wrapped = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) outcome.get("body");
        boolean ok = !Boolean.FALSE.equals(outcome.get("ok"));
        wrapped.put("ok", ok);
        if (ok) {
            wrapped.put("result", body == null ? Map.of() : body);
            wrapped.put("summary", AssistantEvents.summarize(
                    Map.of("ok", true, "result", body == null ? Map.of() : body), 0L));
        } else {
            String error = String.valueOf(outcome.getOrDefault("error", "工具执行失败"));
            wrapped.put("error", error);
        }
        return wrapped;
    }

    // ── 分派 ────────────────────────────────────────────────────────

    private Object dispatch(String name, Map<String, Object> args) {
        return switch (name) {
            case "get_stock_quote" -> getStockQuote(args);
            case "get_stock_daily" -> getStockDaily(args);
            case "get_stock_analysis" -> getStockAnalysis(args);
            case "get_sector_rotation" -> getSectorRotation(args);
            case "list_signals" -> listSignals();
            case "get_sync_status" -> getSyncStatus();
            case "get_market_overview" -> getMarketOverview(args);
            case "get_indices" -> getIndices(args);
            case "get_watchlist" -> getWatchlist();
            case "get_abnormal" -> getAbnormal(args);
            case "get_lots" -> getLots();
            case "run_strategy" -> runStrategy(args);
            case "get_factor_values" -> getFactorValues(args);
            case "check_data_coverage" -> checkDataCoverage();
            case "get_market_regime" -> getMarketRegime(args);
            case "get_regime_history" -> getRegimeHistory(args);
            case "list_strategies" -> listStrategies(args);
            case "get_strategy_detail" -> getStrategyDetail(args);
            case "search_research_artifacts" -> searchResearchArtifacts(args);
            case "get_backtest_runs" -> getBacktestRuns(args);
            case "get_signal_stats" -> getSignalStats(args);
            case "add_to_watchlist" -> addToWatchlist(args);
            case "create_signal_strategy" -> createSignalStrategy(args);
            case "sync_data" -> syncData();
            default -> throw new IllegalArgumentException("未知工具: " + name);
        };
    }

    // ── 只读工具 ─────────────────────────────────────────────────────

    private Object getStockQuote(Map<String, Object> args) {
        List<String> symbols = symbols(args, "symbols", 20);
        List<SnapshotQuote> quotes = new ArrayList<>();
        Set<String> cached = new HashSet<>();
        for (SnapshotQuote quote : snapshotCache.values()) {
            cached.add(quote.symbol());
        }
        for (String symbol : symbols) {
            // 轮询池内直接读缓存（不打上游）；池外即时取一次
            if (cached.contains(symbol)) {
                snapshotCache.values().stream()
                        .filter(q -> q.symbol().equals(symbol))
                        .findFirst()
                        .ifPresent(quotes::add);
            } else {
                quotes.addAll(snapshotFetchExe.fetch(List.of(symbol)));
            }
        }
        if (quotes.isEmpty()) {
            throw new IllegalStateException("未取到行情数据（上游不可用或代码无效）: " + symbols);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("quotes", quotes.stream().map(AssistantToolGateway::quoteRow).toList());
        // M56 附图（上游 _get_stock_quote 同式）：单只查询附当日分时小图；批量 N 只
        // 附 N 张图会淹没回答，不附。本地无分钟数据/失败 → 不附（上游 try/except 同义）。
        if (symbols.size() == 1 && quotes.size() == 1) {
            Map<String, Object> chart = intradayChart(quotes.get(0));
            if (chart != null) {
                out.put("charts", List.of(chart));
            }
        }
        return out;
    }

    /** M56：当日分时小图（最后一会话）+ 快照昨收基准线；本地无分时返回 null 不阻断。 */
    private Map<String, Object> intradayChart(SnapshotQuote quote) {
        try {
            List<MinuteKlineQryExe.Session> sessions = minuteKlineQryExe.range(quote.symbol(), 1);
            MinuteKlineQryExe.Session session = sessions.isEmpty()
                    ? null : sessions.get(sessions.size() - 1);
            if (session == null || session.rows() == null || session.rows().size() < 2) {
                return null;
            }
            Double prevClose = quote.prevClose() != null ? quote.prevClose() : session.prevClose();
            return AssistantCharts.intraday(quote.symbol(), nameOf(quote.symbol()),
                    session.rows(), prevClose);
        } catch (RuntimeException e) {
            return null;   // 上游 try/except 同语义：本地无分钟数据不阻断行情回答
        }
    }

    /** instruments 真名（M56 附图图头）；缺位 null → payload 省键。 */
    private String nameOf(String symbol) {
        try {
            return instruments.namesBySymbol(List.of(symbol)).get(symbol);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, Object> quoteRow(SnapshotQuote quote) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", quote.symbol());
        row.put("name", quote.name());
        row.put("last_price", quote.lastPrice());
        row.put("prev_close", quote.prevClose());
        row.put("open", quote.open());
        row.put("high", quote.high());
        row.put("low", quote.low());
        row.put("volume", quote.volume());
        row.put("amount", quote.amount());
        row.put("change_pct", quote.changePct());
        row.put("epoch_millis", quote.epochMillis());
        row.values().removeIf(Objects::isNull);
        return row;
    }

    private Object getStockDaily(Map<String, Object> args) {
        String symbol = requiredSymbol(args, "symbol");
        int days = clampInt(args.get("days"), 5, 250, 60);
        KlineDailyQryExe.Result result = klineDailyQryExe.query(symbol, days);
        List<Map<String, Object>> rows = new ArrayList<>();
        Double previousClose = null;
        for (KlineDailyQryExe.Row row : result.rows()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("date", row.kline().date() == null ? null : row.kline().date().toString());
            item.put("open", row.kline().open());
            item.put("high", row.kline().high());
            item.put("low", row.kline().low());
            item.put("close", row.kline().close());
            item.put("volume", row.kline().volume());
            item.put("amount", row.kline().amount());
            // KlineRow 不携带 change_pct（raw 收盘价口径）——由相邻两根 close 推导，
            // 首根缺前收 → null 不造数（ADR-0003 语义）。
            if (previousClose != null && previousClose != 0.0) {
                item.put("change_pct", (row.kline().close() - previousClose) / previousClose * 100.0);
            }
            previousClose = row.kline().close();
            item.values().removeIf(Objects::isNull);
            rows.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("symbol", result.symbol());
        String name = nameOf(result.symbol());
        out.put("name", name);
        out.put("days", days);
        out.put("count", rows.size());
        out.put("rows", rows);
        if (rows.isEmpty()) {
            out.put("note", "该标的在本地 enriched 分区内无日 K 数据");
        }
        // M56 附图（上游 _get_stock_daily 同式）：≥2 根才附日K小图（封顶 120 根）
        Map<String, Object> chart = AssistantCharts.dailyKline(result.symbol(), name, rows);
        if (chart != null) {
            out.put("charts", List.of(chart));
        }
        return out;
    }

    /**
     * M58（上游 _get_stock_analysis 同语义）：个股关键价位分析——120 日窗口的
     * 支撑/压力/枢轴/布林等价位与文字摘要，复用 {@code StockLevelsQryExe}
     * （/api/stock-analysis/levels 同源，页面与助手看同一口径）。上游回传的
     * latest 行在 levels 摘要内已有等价信息；带状通道日序列（series）对模型无用
     * 不回传——「省略时间序列」上游 _get_sector_rotation 同思路。
     */
    private Object getStockAnalysis(Map<String, Object> args) {
        String symbol = requiredSymbol(args, "symbol");
        Map<String, Object> levels = stockLevelsQryExe.levels(symbol, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("symbol", symbol);
        out.put("name", nameOf(symbol));
        out.put("close", levels.get("close"));
        out.put("summary", levels.get("summary"));
        out.put("levels", levels.get("levels"));
        return out;
    }

    /**
     * M58（上游 _get_sector_rotation 同语义）：板块轮动榜与切换事件。kind 须为
     * concept/industry（Exe 校验同式）；no_data/empty 状态如实短表返回（上游
     * 同式）；sectors 封顶 top、cross_events 封顶 20，时间序列矩阵省略。
     */
    private Object getSectorRotation(Map<String, Object> args) {
        String kind = text(args.get("kind"), "concept");
        int top = clampInt(args.get("top"), 10, 50, 20);
        // sortBy 为 Exe 必填校验（fail-closed）——取 /api/sector-rotation 契约同款
        // 默认 activity（上游工具面 build_sector_rotation 内部默认排序的 Java 对应）；
        // 工具 schema 不暴露 sort（与上游工具面同参面，只 kind/top）。
        Map<String, Object> data = sectorRotationExe.build(kind, null, top,
                null, null, null, null, "activity");
        String status = String.valueOf(data.get("status"));
        Map<String, Object> out = new LinkedHashMap<>();
        if ("no_data".equals(status) || "empty".equals(status)) {
            out.put("status", status);
            out.put("reason", data.get("reason"));
            return out;
        }
        out.put("kind", kind);
        out.put("status", status);
        if (data.get("sectors") instanceof List<?> sectors) {
            out.put("sectors", sectors.stream().limit(top).toList());
        }
        if (data.get("cross_events") instanceof List<?> cross) {
            out.put("cross_events", cross.stream().limit(20).toList());
        }
        out.put("note", "已省略时间序列矩阵，只保留板块榜与切换事件。");
        return out;
    }

    /**
     * M58（上游 _list_signals 同语义）：当前用户的自定义信号库列表——与
     * {@code create_signal_strategy} 同一存储布局
     * {@code {data.dir}/user_data/custom_signals/{userId}/{id}.json}（M10b deviations
     * 同款直读约定）。损坏文件跳过（fail-closed 不臆造）；封顶 100（上游 [:100]）。
     */
    private Object listSignals() {
        Path dir = Path.of(dataProperties.getDir(), "user_data", "custom_signals",
                String.valueOf(ownerUserId));
        List<Map<String, Object>> rows = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            List<Path> files;
            try (var stream = Files.list(dir)) {
                files = stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                        .sorted().toList();
            } catch (IOException e) {
                files = List.of();
            }
            for (Path file : files) {
                if (rows.size() >= 100) {
                    break;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> def = JSON.readValue(file.toFile(), Map.class);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", def.get("id"));
                    row.put("name", def.get("name"));
                    row.put("kind", def.get("kind"));
                    row.put("enabled", def.get("enabled"));
                    row.put("conditions_count",
                            def.get("conditions") instanceof List<?> l ? l.size() : null);
                    row.values().removeIf(Objects::isNull);
                    rows.add(row);
                } catch (IOException ignored) {
                    // 损坏信号文件跳过——列表如实呈现其余条目
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("rows", rows);
        if (rows.isEmpty()) {
            out.put("note", "当前用户还没有自定义信号；create_signal_strategy 可创建。");
        }
        return out;
    }

    /**
     * M58（上游 _get_sync_status 同语义）：数据任务进度——最近 5 次管道作业
     * （id/job_name/trade_date/status/error/起止/耗时秒；无 stage/progress 面，
     * 缺键省略）。有 RUNNING 作业不加 note；否则如实告知空闲（上游同式）。
     * 财务调度器本仓无对应面（financial-sync 未规划），不伪造字段。
     */
    private Object getSyncStatus() {
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean running = false;
        for (PipelineJobStore.PipelineJob job : jobStore.recent(5)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", job.id());
            row.put("job_name", job.jobName());
            row.put("trade_date", job.tradeDate() == null ? null : job.tradeDate().toString());
            row.put("status", job.status());
            row.put("error", job.errorSummary());
            row.put("started_at", job.startedAt() == null ? null : job.startedAt().toString());
            row.put("finished_at", job.finishedAt() == null ? null : job.finishedAt().toString());
            row.put("duration_s", job.durationMs() == null ? null : job.durationMs() / 1000);
            row.values().removeIf(Objects::isNull);
            if (PipelineJobStore.STATUS_RUNNING.equals(job.status())) {
                running = true;
            }
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recent_jobs", rows);
        if (!running) {
            out.put("note", "当前没有正在运行的数据任务。");
        }
        return out;
    }

    private Object getMarketOverview(Map<String, Object> args) {
        LocalDate asOf = optionalDate(args.get("as_of"));
        Map<String, Object> overview = overviewQryExe.marketOverview(asOf);
        return overview == null ? Map.of("note", "无市场总览数据（enriched 未就绪）") : overview;
    }

    private Object getIndices(Map<String, Object> args) {
        List<String> symbols = optionalSymbols(args, "symbols", 20);
        List<Map<String, Object>> quotes = symbols.isEmpty()
                ? indexQuoteQryExe.quotes(null)
                : indexQuoteQryExe.quotes(symbols);
        return Map.of("indices", quotes);
    }

    private Object getWatchlist() {
        return Map.of("entries", watchlistQuoteQryExe.quotes());
    }

    private Object getAbnormal(Map<String, Object> args) {
        String scope = text(args.get("scope"), "intraday");
        int limit = clampInt(args.get("limit"), 1, 100, 20);
        return "daily".equals(scope)
                ? abnormalViewExe.overview(0.0, limit)
                : abnormalViewExe.intraday(limit);
    }

    private Object getLots() {
        return Map.of("lots", lotExe.list());
    }

    private Object runStrategy(Map<String, Object> args) {
        String strategyId = text(args.get("strategy_id"), null);
        if (strategyId == null) {
            throw new IllegalArgumentException("strategy_id 必填");
        }
        Collection<String> pool = optionalSymbols(args, "pool", 200);
        LocalDate asOf = optionalDate(args.get("as_of"));
        ScreenerRunExe.ScreenerRunResult result = screenerRunExe.runPreset(strategyId, pool, asOf);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", result.asOf());
        out.put("strategy", result.strategy());
        out.put("total", result.total());
        out.put("elapsed_ms", result.elapsedMs());
        // 只回前 50 行：模型不需要全量，全量会撑爆上下文
        List<Map<String, Object>> rows = result.rows();
        out.put("returned", Math.min(rows.size(), 50));
        out.put("rows", rows.size() <= 50 ? rows : rows.subList(0, 50));
        if (rows.size() > 50) {
            out.put("note", "共 " + rows.size() + " 行，只返回前 50 行");
        }
        return out;
    }

    private Object getFactorValues(Map<String, Object> args) {
        List<String> symbols = symbols(args, "symbols", 20);
        List<String> factors = stringList(args.get("factors"), 20);
        if (factors.isEmpty()) {
            throw new IllegalArgumentException("factors 必填");
        }
        FactorMatrix matrix = factorPanelLoader.loadFullHistory(Set.copyOf(symbols), null);
        Map<String, Map<String, Object>> bySymbol = new LinkedHashMap<>();
        for (int row = 0; row < matrix.rowCount(); row++) {
            String symbol = matrix.symbol(row);
            if (!symbols.contains(symbol)) {
                continue;
            }
            Map<String, Object> values = bySymbol.computeIfAbsent(symbol, k -> new LinkedHashMap<>());
            for (String factor : factors) {
                double[] column = matrix.column(factor);
                if (column == null) {
                    values.put(factor, null);
                    continue;
                }
                double value = column[row];
                values.put(factor, Double.isNaN(value) ? null : value);
            }
            values.put("date", matrix.date(row) == null ? null : matrix.date(row).toString());
        }
        if (bySymbol.isEmpty()) {
            throw new IllegalStateException("候选标的在面板内无数据: " + symbols);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("values", bySymbol);
        out.put("factors", factors);
        out.put("note", "取各标的最后一个可用交易日；null = 该因子在此标的无值（不足预热或数据缺失）");
        return out;
    }

    private Object checkDataCoverage() {
        Map<String, Object> status = new LinkedHashMap<>(dataStatusQryExe.status());
        LocalDate latest = factorPanelLoader.latestDate();
        status.put("panel_latest_date", latest == null ? null : latest.toString());
        return status;
    }

    /**
     * M11-P4：市场环境（情绪周期）。合并 latest（当前阶段+当日梯队）与 states
     * 分布（默认 60 日）——两个查询都是纯本地读，一次调用给齐「位置+驱动+分布」。
     * row=null（尚未重算）如实透传，模型按系统提示词声明「数据不可用」。
     */
    private Object getMarketRegime(Map<String, Object> args) {
        int days = 60;
        Object rawDays = args.get("days");
        if (rawDays instanceof Number n) {
            days = Math.max(7, Math.min(1000, n.intValue()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> latest = new LinkedHashMap<>(regimeBuilderExe.latestQuery());
        out.put("latest", latest.get("row"));
        Map<String, Object> states = new LinkedHashMap<>(regimeBuilderExe.statesQuery(days));
        out.put("state_distribution", states.get("distribution"));
        out.put("distribution_days", states.get("days"));
        out.put("note", "phase=情绪周期阶段(EMA平滑+2日确认)；应对提示仅供研究参考，不构成投资建议");
        return out;
    }

    /**
     * M13-P3：环境历史时序（时光机）——最近 N 日逐日紧凑行。全字段行按
     * 上下文预算做紧凑投影（日期/阶段/状态/综合分/涨停跌停/涨跌家数/成交额）；
     * 升序时序（末行=最新）。供「最近 N 天有几天冰点」「月初和现在差在哪」
     * 等跨日时间维问题。
     */
    private Object getRegimeHistory(Map<String, Object> args) {
        int days = 30;
        Object rawDays = args.get("days");
        if (rawDays instanceof Number n) {
            days = Math.max(1, Math.min(250, n.intValue()));
        }
        Map<String, Object> raw = regimeBuilderExe.historyQuery(null, null, days);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) raw.get("rows");
        List<Map<String, Object>> compact = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> c = new LinkedHashMap<>();
            for (String k : new String[] {"date", "phase", "state", "score", "limit_up",
                    "limit_down", "up_count", "down_count", "total_amount"}) {
                c.put(k, r.get(k));
            }
            compact.add(c);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days_returned", compact.size());
        out.put("rows", compact);
        out.put("note", "升序时序（末行=最新）；phase=情绪周期阶段；仅供研究参考，不构成投资建议");
        return out;
    }

    /**
     * M15-P4：回测运行历史（V40 留痕表读面，BacktestRunsExe.list 同源）。
     * 仅本人留痕（跨用户查无此条）；列表行投影键与 /api/backtest/runs 契约一致。
     */
    private Object getBacktestRuns(Map<String, Object> args) {
        int limit = 5;
        Object n = args.get("limit");
        if (n instanceof Number num) {
            limit = Math.max(1, Math.min(20, num.intValue()));
        }
        String status = text(args.get("status"), null);
        if (status != null && status.isBlank()) {
            status = null;
        }
        List<Map<String, Object>> runs = backtestRunsExe.list(ownerUserId, limit, status);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", runs.size());
        out.put("runs", runs);
        out.put("note", "倒序（首行=最新）；SUCCEEDED 行含收益/回撤/夏普指标；"
                + "历史模拟回测不构成投资建议");
        return out;
    }

    /**
     * M16-P4：选股命中回灌统计（V41 screener_hit_evals 读面，ScreenerHitEvalExe
     * 同源）。只呈现事实——不含策略优劣评价，无自动校准/加权面（荐股红线）。
     */
    private Object getSignalStats(Map<String, Object> args) {
        String strategyId = text(args.get("strategy_id"), null);
        if (strategyId != null && strategyId.isBlank()) {
            strategyId = null;
        }
        Map<String, Object> stats = hitEvalExe.stats(ownerUserId, strategyId);
        Map<String, Object> out = new LinkedHashMap<>(stats);
        out.put("note", "命中 = 信号日后 N 个交易日方向收益 > 0；n 为已结算样本数，"
                + "样本少时不足以判断策略优劣；统计不构成投资建议");
        return out;
    }

    /**
     * M12-P1：分析策略框架列表（DSA strategies/*.yaml 15 套，StrategyLibrary）。
     * 可选 regime 标签过滤（trending_up/trending_down/sideways/volatile/
     * sector_hot）；轻量行（无 instructions 全文，详情用 get_strategy_detail）。
     */
    private Object listStrategies(Map<String, Object> args) {
        String regime = text(args.get("regime"), null);
        List<Map<String, Object>> rows = strategyLibrary.all().stream()
                .filter(a -> regime == null || regime.isBlank()
                        || a.marketRegimes().contains(regime))
                .map(a -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("name", a.name());
                    row.put("display_name", a.displayName());
                    row.put("description", a.description());
                    row.put("category", a.category());
                    row.put("aliases", a.aliases());
                    row.put("market_regimes", a.marketRegimes());
                    return row;
                })
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategies", rows);
        out.put("total", rows.size());
        out.put("note", "分析框架只提供分析思路，不构成标的推荐");
        return out;
    }

    /** M12-P1：单套分析框架详情（instructions 全文 + 交易理念编号；未知名如实 found:false）。 */
    private Object getStrategyDetail(Map<String, Object> args) {
        String name = text(args.get("name"), null);
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name 必填（策略英文名或中文别名）");
        }
        return strategyLibrary.byNameOrAlias(name)
                .<Object>map(a -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("found", true);
                    out.put("name", a.name());
                    out.put("display_name", a.displayName());
                    out.put("description", a.description());
                    out.put("category", a.category());
                    out.put("aliases", a.aliases());
                    out.put("market_regimes", a.marketRegimes());
                    out.put("core_rules", a.coreRules());
                    out.put("instructions", a.instructions());
                    out.put("note", "分析框架仅供研究参考，不构成投资建议、不荐股");
                    return out;
                })
                .orElseGet(() -> Map.of("found", false, "name", name,
                        "note", "无此名称/别名的分析策略框架，可用 list_strategies 查看全部"));
    }

    /**
     * M12-P2.6：检索研究档案（只读——档案 append-only，工具只查不改）。
     * 返回快照行（id/subject/version/title/source/conclusion 截 600 字/
     * evidence/missing/context/created_at）。零命中如实空表（模型按「无档案」
     * 回答，不编造历史判断）。
     */
    private Object searchResearchArtifacts(Map<String, Object> args) {
        String subject = text(args.get("subject"), null);
        String keyword = text(args.get("keyword"), null);
        int limit = 8;
        if (args.get("limit") instanceof Number n) {
            limit = Math.max(1, Math.min(20, n.intValue()));
        }
        List<Map<String, Object>> rows = artifactStore.search(ownerUserId, subject, keyword, limit)
                .stream()
                .map(a -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", a.id());
                    row.put("subject", a.subject());
                    row.put("version", a.version());
                    row.put("title", a.title());
                    row.put("source", a.source());
                    row.put("conclusion", a.conclusion().length() > 600
                            ? a.conclusion().substring(0, 600) + "…" : a.conclusion());
                    row.put("evidence", a.evidence());
                    row.put("missing", a.missing());
                    row.put("context", a.context());
                    row.put("created_at", a.createdAt());
                    return row;
                })
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("matches", rows);
        out.put("total", rows.size());
        out.put("note", "研究档案为用户手动/一键固化的历史判断快照，仅供回顾，不构成投资建议");
        return out;
    }

    // ── 写操作（已过确认闸门）─────────────────────────────────────────

    private Object addToWatchlist(Map<String, Object> args) {
        List<String> symbols = symbols(args, "symbols", 20);
        String note = text(args.get("note"), "");
        List<Map<String, Object>> entries = watchlistExe.addBatch(symbols, note, null, null).entries();
        return Map.of("added", symbols, "entries", entries);
    }

    private Object createSignalStrategy(Map<String, Object> args) {
        String id = text(args.get("id"), null);
        if (id == null || !SIGNAL_ID_RE.matcher(id).matches()) {
            throw new IllegalArgumentException("信号 id 仅允许小写字母、数字、下划线（1-40 字符）");
        }
        String name = text(args.get("name"), id);
        String kind = text(args.get("kind"), "exit");
        Object conditions = args.get("conditions");
        if (!(conditions instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException("conditions 至少需要一条条件");
        }
        Map<String, Object> signal = new LinkedHashMap<>();
        signal.put("id", id);
        signal.put("name", name);
        signal.put("kind", kind);
        signal.put("enabled", true);
        signal.put("conditions", list);
        // 与 CustomSignalTspController 同一存储布局：{data.dir}/user_data/custom_signals/{userId}/{id}.json
        Path file = Path.of(dataProperties.getDir(), "user_data", "custom_signals",
                String.valueOf(ownerUserId), id + ".json");
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(id + ".json." + System.nanoTime() + ".tmp");
            Files.writeString(tmp, JSON.writeValueAsString(signal), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new IllegalStateException("信号写入失败: " + e.getMessage(), e);
        }
        return Map.of("signal_id", id, "column", "csg_" + id,
                "note", "信号已写入信号库；到策略页引用此列即可生效");
    }

    private Object syncData() {
        PipelineJobRunner.RunResult result = pipelineJobRunner.run("pipeline", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("job", result.jobName());
        out.put("trade_date", result.tradeDate() == null ? null : result.tradeDate().toString());
        out.put("status", result.status());
        out.put("note", "盘后管道已触发（后台执行）；完成前部分数据仍停留在旧交易日");
        return out;
    }

    // ── 护栏：超时 / 降级 / 截断 / 上下文桥接 ─────────────────────────────

    /**
     * 统一护栏：超时与异常都降级为 {@code {ok:false, error}}，不向对话流抛异常
     * （一个工具失败不该让整轮对话哑掉——模型可以换个工具或改口述）。
     */
    Map<String, Object> guarded(String toolName, Supplier<Object> body) {
        Future<Object> future = guardExecutor.submit(() -> withOwner(body));
        Object result;
        try {
            result = future.get(TOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            log.warn("assistant tool {} timeout after {}s", toolName, TOOL_TIMEOUT_SECONDS);
            return Map.of("ok", false, "error",
                    "工具超时（>" + TOOL_TIMEOUT_SECONDS + "s），请缩小请求范围或稍后重试");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return Map.of("ok", false, "error", "工具执行被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.info("assistant tool {} failed: {}", toolName, cause.toString());
            String message = cause.getMessage() == null
                    ? cause.getClass().getSimpleName() : cause.getMessage();
            return Map.of("ok", false, "error", truncate(message, 2000));
        }
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("ok", true);
        wrapped.put("body", truncateBody(result));
        return wrapped;
    }

    /**
     * 结果按 UTF-8 字节截断（防上下文爆炸）。超限时退化为字符串说明而不是截半的 JSON
     * ——模型宁愿看到「太大了，请缩小范围」也不要收到残缺结构。
     */
    Object truncateBody(Object result) {
        if (result == null) {
            return Map.of();
        }
        try {
            String json = JSON.writeValueAsString(result);
            if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_RESULT_BYTES) {
                return result;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> map = JSON.readValue(json, Map.class);
            Map<String, Object> note = new LinkedHashMap<>();
            note.put("ok", true);
            note.put("note", "结果过大（" + json.getBytes(StandardCharsets.UTF_8).length
                    + " 字节），已省略明细；请缩小范围（减少标的数/条数/天数）后重试");
            return note;
        } catch (Exception e) {
            return Map.of("ok", true, "note", "结果序列化失败: " + e.getClass().getSimpleName());
        }
    }

    /** 会话属主的 SecurityContext 桥接：虚拟线程内 {@link UserContextResolver} 可取到用户。 */
    private <T> T withOwner(Supplier<T> body) {
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        // principal 必须是 username 字符串——UserContextResolver 走 authentication.getName() 反查
        ctx.setAuthentication(new UsernamePasswordAuthenticationToken(ownerUsername, "N/A", List.of()));
        SecurityContextHolder.setContext(ctx);
        try {
            return body.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    static String truncate(String text, int maxBytes) {
        if (text == null) {
            return "";
        }
        if (text.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int width = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + width > maxBytes) {
                break;
            }
            sb.appendCodePoint(cp);
            bytes += width;
            i += Character.charCount(cp);
        }
        return sb + "…";
    }

    // ── 参数解析（统一 fail-closed：缺必填即报错，不静默补默认）────────────────

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value, int max) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item).trim());
                }
                if (out.size() >= max) {
                    break;
                }
            }
            return out;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? List.of() : List.of(text);
    }

    private static List<String> symbols(Map<String, Object> args, String key, int max) {
        List<String> list = optionalSymbols(args, key, max);
        if (list.isEmpty()) {
            throw new IllegalArgumentException(key + " 必填（标的代码列表）");
        }
        return list;
    }

    private static List<String> optionalSymbols(Map<String, Object> args, String key, int max) {
        List<String> list = stringList(args.get(key), max);
        for (String symbol : list) {
            if (!SYMBOL_RE.matcher(symbol).matches()) {
                throw new IllegalArgumentException("代码格式非法: " + truncate(symbol, 40));
            }
        }
        return list;
    }

    private static String requiredSymbol(Map<String, Object> args, String key) {
        String symbol = text(args.get(key), null);
        if (symbol == null) {
            throw new IllegalArgumentException(key + " 必填");
        }
        if (!SYMBOL_RE.matcher(symbol).matches()) {
            throw new IllegalArgumentException("代码格式非法: " + truncate(symbol, 40));
        }
        return symbol;
    }

    private static String text(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? fallback : text;
    }

    private static int clampInt(Object value, int low, int high, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            int parsed = value instanceof Number number
                    ? number.intValue() : Integer.parseInt(String.valueOf(value).trim());
            return Math.max(low, Math.min(high, parsed));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static LocalDate optionalDate(Object value) {
        String text = text(value, null);
        if (text == null) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式须为 YYYY-MM-DD: " + truncate(text, 40));
        }
    }
}
