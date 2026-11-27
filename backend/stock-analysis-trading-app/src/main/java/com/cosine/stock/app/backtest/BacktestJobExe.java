package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.market.executor.ExtEvaluationContext;
import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.client.exception.BacktestErrors;
import com.cosine.stock.app.strategy.CustomSignalLibrary;
import com.cosine.stock.app.strategy.StrategyConfigExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.backtest.BacktestEngine;
import com.cosine.stock.domain.backtest.BenchmarkMetrics;
import com.cosine.stock.domain.backtest.CustomSignalLookup;
import com.cosine.stock.domain.backtest.BuiltinPositionPolicies;
import com.cosine.stock.domain.backtest.MatcherConfig;
import com.cosine.stock.domain.backtest.NumericCompat;
import com.cosine.stock.domain.backtest.PriceBasis;
import com.cosine.stock.domain.backtest.SimResult;
import com.cosine.stock.domain.backtest.SimStats;
import com.cosine.stock.domain.backtest.StrategyBacktestService;
import com.cosine.stock.domain.backtest.TradeRecord;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.signal.EntryOverlay;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.backtest.BacktestRunRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 回测执行编排（票 M4-03）：进程内<b>虚拟线程</b>执行（Java 无 GIL，不上子进程）+
 * 可中断注册表（cancel 置中断位，引擎循环检查点退出）+ PanelCache 包裹的 enriched
 * 装载（{@link BacktestMarketView}）。/strategy/run、/strategy/stream、/run 三条
 * 入口共用同一编排与结果装配（同引擎同口径）。
 *
 * <p>区间/预热语义：{@code end} 缺省 = 本地 enriched 最新交易日、再退今天（TSP
 * date.today() 同序退让）；{@code start} 缺省 = end − {@value #DEFAULT_DAYS} 日
 * （TSP FACTOR_DEFAULT_DAYS=180 同值）——<b>裁量声明</b>：TSP stream 的 start 缺省
 * 为 earliest_daily_date 优先全历史分支（api/backtest.py L544-547）未移植，本地取
 * 180 日窗；模拟域 [start, end] 走编排请求
 * {@code range}（TSP formal_range 排除预热段），装载按
 * {@link BacktestMarketView#LOOKBACK_DAYS} 分区预热指标。
 *
 * <p>结果装配：StrategyBacktestResult 契约形状（api-contract §2.8，TSP dataclass
 * 字段名 snake_case 逐字段对齐）；benchmark_curve 读 {@code kline_index_daily}
 * 真数据（M16-P2 接线：此前「本地无指数日K数据面」的恒空注释已过时——数据面自
 * checkpoint §三十三在盘，只是装配层未接）；指数无数据/断档 → 空表 fail-open
 * （上游 _build_benchmark_curve 同语义）；factor_attribution 恒 null（因子
 * 快照归因归因子平台票接线）。
 */
@Component
public class BacktestJobExe {

    private static final Logger log = LoggerFactory.getLogger(BacktestJobExe.class);

    /** 留痕序列化（MiningRunExe 同款 static 实例）。 */
    static final ObjectMapper JSON = new ObjectMapper();

    /** start 缺省回看自然日（TSP FACTOR_DEFAULT_DAYS）。 */
    public static final int DEFAULT_DAYS = 180;

    /**
     * 基准指数（M16-P2）：对齐上游 {@code BENCHMARK_SYMBOL}（strategy.py:77
     * 000001.SH 上证指数；vendor 图例「同期上证指数」同源）。
     */
    public static final String BENCHMARK_SYMBOL = "000001.SH";

    /** 基准指数展示名（上游 _build_benchmark_curve 字面量同值）。 */
    private static final String BENCHMARK_NAME = "上证指数";

    private final BacktestJobRegistry registry;
    private final BacktestMarketView marketView;
    private final BacktestQuotaService quota;
    private final UserContextResolver users;
    private final ParquetMinuteKlineRepository minuteRepo;
    private final TickFlowClient tickFlow;
    private final CompositeStrategyStore compositeStore;
    private final com.cosine.stock.app.strategy.CustomSignalLibrary signalLibrary;
    private final StrategyConfigExe configExe;
    private final BacktestRunRepository runStore;
    private final ParquetKlineRepository indexKline;
    /** ext_ 评估列白名单源（M142：csg_ 定义校验 + overlay 白名单）。 */
    private final ExtEvaluationContext extContext;
    /** 回测扩展数据执行面（M142：entry_filters 门 + 运行级 ext 值源）。 */
    private final BacktestExtFilterExe extFilters;
    private final StrategyRegistry strategyRegistry = StrategyRegistry.withBuiltinDefaults();
    /** 虚拟线程执行器（任务自身 CPU 密集但以 IO 等待/长循环为主；上限由配额闸约束）。 */
    private final ExecutorService executor;

    public BacktestJobExe(BacktestJobRegistry registry, BacktestMarketView marketView,
                          BacktestQuotaService quota, UserContextResolver users,
                          ParquetMinuteKlineRepository minuteRepo, TickFlowClient tickFlow,
                          CompositeStrategyStore compositeStore,
                          CustomSignalLibrary signalLibrary, StrategyConfigExe configExe,
                          BacktestRunRepository runStore,
                          @Qualifier("parquetIndexKlineRepository")
                          ParquetKlineRepository indexKline,
                          ExtEvaluationContext extContext, BacktestExtFilterExe extFilters) {
        this.registry = registry;
        this.marketView = marketView;
        this.quota = quota;
        this.users = users;
        this.minuteRepo = minuteRepo;
        this.tickFlow = tickFlow;
        this.compositeStore = compositeStore;
        this.signalLibrary = signalLibrary;
        this.configExe = configExe;
        this.runStore = runStore;
        this.indexKline = indexKline;
        this.extContext = extContext;
        this.extFilters = extFilters;
        ThreadFactory factory = Thread.ofVirtual().name("backtest-run-", 0).factory();
        this.executor = Executors.newThreadPerTaskExecutor(factory);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    /** stream 入口的启动产物：job + 是否本次创建（幂等订阅既有任务）。 */
    public record Launch(BacktestJobRegistry.Job job, boolean created) {
    }

    /**
     * 发起（或在同参同用户下复用）策略回测任务：job key 全参数摘要 + user 维度；
     * 新任务经配额闸（日配额/并发上限，429 形状）后虚拟线程异步执行。
     * 重复提交同参任务：命中既有 job（不重复计数不重复执行，TSP 订阅语义）。
     */
    public Launch launchStrategy(BacktestRequests.StrategyParams params) {
        return launchStrategy(params, false);
    }

    /**
     * 发起（{@code force} 强制重跑：同 key 已完成任务丢弃重建，TSP force 语义）；
     * 等待队列满（注册表 {@code _MAX_ACTIVE_JOBS}）抛 WorkBusy → controller 429。
     */
    public Launch launchStrategy(BacktestRequests.StrategyParams params, boolean force) {
        String user = users.currentUsername();
        long userId = quota.currentUserId();
        String key = BacktestJobRegistry.jobKey(user,
                BacktestRequests.canonicalKeyPayload(params));
        BacktestJobRegistry.Entry entry = registry.getOrCreateEntry(key, user, force);
        if (!entry.created()) {
            return new Launch(entry.job(), false);
        }
        BacktestQuotaService.ReleaseHandle handle;
        try {
            handle = quota.acquire(userId);
        } catch (RuntimeException | Error e) {
            // 配额拒绝也必须终态（TSP _finish_job 不变量：任何失败都有终态）——
            // 否则孤儿 job 永不过期，同参重试命中 created=false 分支永无终态（审查 B1）
            entry.job().complete(null,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            registry.remove(key);
            throw e;
        }
        executor.execute(() -> runJob(entry.job(), params, handle, userId));
        return new Launch(entry.job(), true);
    }

    /** 同步执行（/strategy/run / /run 体面）：直接产出完整结果负载。 */
    public Map<String, Object> executeSync(BacktestRequests.StrategyParams params) {
        long userId = quota.currentUserId();   // 请求线程固化（覆盖档按 userId 隔离读取）
        return executeStrategy(params, null, null, userId);
    }

    /** 基础回测（POST /run）：entries/exits 策略 id 列表 → 同一 matrix 引擎
     * （信号掩码构造与策略路径完全同一条编排，不引 vectorbt）；与策略回测共用
     * per-user 配额闸（V17 注册口径「策略回测/基础回测共用」）。
     * csg_ 前缀 entry/exit id 经当前用户信号库解析求值（checkpoint §二十一）。 */
    public Map<String, Object> runBasic(List<String> symbols, List<String> entries,
                                        List<String> exits, LocalDate start, LocalDate end,
                                        Double stopLossPct, Integer maxHoldDays, Double feesPct,
                                        Double slippageBps, String matching) {
        return runBasic(symbols, entries, exits, start, end, stopLossPct, maxHoldDays,
                feesPct, slippageBps, matching, "stock");
    }

    /** 同上（checkpoint §四十 CI 补修）：asset_type 穿透基础回测——null 缺省 stock；
     * 非 stock|etf 400（与策略路径 BacktestRequests.parse 同校验同 detail）。 */
    public Map<String, Object> runBasic(List<String> symbols, List<String> entries,
                                        List<String> exits, LocalDate start, LocalDate end,
                                        Double stopLossPct, Integer maxHoldDays, Double feesPct,
                                        Double slippageBps, String matching, String assetType) {
        return runBasic(symbols, entries, exits, start, end, stopLossPct, maxHoldDays,
                feesPct, slippageBps, matching, assetType, null);
    }

    /**
     * 同上（M142）：{@code entryFiltersJson} = entry_filters 请求体（JSON 串或已
     * 结构化的嵌套对象经控制器序列化）——结构校验在 {@link BacktestEntryFilters#parse}
     * （400），语义校验在执行期装门（同步路径 400 / 上游 _err 同语义）；null = 不过滤。
     */
    public Map<String, Object> runBasic(List<String> symbols, List<String> entries,
                                        List<String> exits, LocalDate start, LocalDate end,
                                        Double stopLossPct, Integer maxHoldDays, Double feesPct,
                                        Double slippageBps, String matching, String assetType,
                                        String entryFiltersJson) {
        String face = assetType == null ? "stock" : assetType;
        if (!"stock".equals(face) && !"etf".equals(face)) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "asset_type must be 'stock' or 'etf': " + face);
        }
        BacktestEntryFilters.parse(entryFiltersJson);   // 结构校验前移（400 连接前预检约定）
        long userId = quota.currentUserId();   // 请求线程固化（库文件按 userId 隔离）
        BacktestQuotaService.ReleaseHandle handle = quota.acquire(userId);
        try {
            BacktestRequests.StrategyParams normalized = new BacktestRequests.StrategyParams(
                    "basic", symbols == null ? List.of() : symbols, start, end,
                    null, null,
                    matching == null ? "close_t" : matching, null, null,
                    feesPct == null ? 0.0002 : feesPct, null, null,
                    slippageBps == null ? 5.0 : slippageBps,
                    10, 1.0, 1_000_000.0, "equal", "position", 5, face, "qfq", false, null,
                    null, null, entryFiltersJson, null, false);
            Set<String> extAvailable = Set.copyOf(extContext.availableColumns());
            return executeBasic(normalized, entries == null ? List.of() : entries,
                    exits == null ? List.of() : exits,
                    stopLossPct, maxHoldDays,
                    entryId -> signalLibrary.find(userId, entryId, extAvailable), userId);
        } finally {
            handle.release();
        }
    }

    /**
     * AI 迭代证据回测（checkpoint §二十三，上游 tool_catalog run_backtest
     * 「全量回测」口径适配）：单 csg_ entry + 全市场面板（symbols 空 =
     * enriched 全量，BacktestMarketView 全域扫描语义）+ 缺省 180 日窗口。
     * 每次 acquire 独立过闸——一轮迭代 = 一次真实回测任务（配额语义与
     * runBasic 同源，多轮迭代按实际回测次数计数）。
     */
    public Map<String, Object> runIterateEvidence(String entryId) {
        long userId = quota.currentUserId();   // 请求线程固化（库文件按 userId 隔离）
        BacktestQuotaService.ReleaseHandle handle = quota.acquire(userId);
        try {
            BacktestRequests.StrategyParams normalized = new BacktestRequests.StrategyParams(
                    "basic", List.of(), null, null,
                    null, null,
                    "close_t", null, null,
                    0.0002, null, null,
                    5.0,
                    10, 1.0, 1_000_000.0, "equal", "position", 5, "stock", "qfq", false, null,
                    null, null, null, null, false);
            return executeBasic(normalized, List.of(entryId), List.of(),
                    null, null,
                    id -> signalLibrary.find(userId, id,
                            Set.copyOf(extContext.availableColumns())), userId);
        } finally {
            handle.release();
        }
    }

    // ── 任务执行 ──────────────────────────────────────────────────────

    private void runJob(BacktestJobRegistry.Job job, BacktestRequests.StrategyParams params,
                       BacktestQuotaService.ReleaseHandle handle, long userId) {
        Map<String, Object> payload = null;
        String error = null;
        try {
            payload = executeStrategy(params,
                    (day, total, date, equity) ->
                            job.addProgress(new BacktestJobRegistry.Progress(day, total, date, equity)),
                    job::cancelled, userId);
            error = job.cancelled() ? "回测已取消" : null;
            job.complete(payload, error, registry.currentRevisions());
        } catch (RuntimeException | Error e) {
            log.error("backtest job {} failed", job.key(), e);
            error = job.cancelled() ? "回测已取消"
                    : (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            job.complete(null, error);
        } finally {
            handle.release();
            recordRun(job, params, userId, payload, error);
        }
    }

    // ── 运行留痕（M14-P1）────────────────────────────────────────────

    /**
     * 终态落史（尽力而为）：成功/失败/取消都入史（CANCELLED 如实不伪装成功）；
     * 摘要入史明细重跑为界——metrics_json 只装 stats 摘录，equity/trades 曲线
     * 不落（参数可复现）。写失败不反噬任务（留痕是旁路产物），仅 log.warn。
     * 配额拒绝路径（launchStrategy 未执行）不入史——没有运行就没有运行记录。
     */
    private void recordRun(BacktestJobRegistry.Job job, BacktestRequests.StrategyParams params,
                           long userId, Map<String, Object> payload, String error) {
        try {
            String status = job.cancelled() ? "CANCELLED"
                    : (error != null ? "FAILED" : "SUCCEEDED");
            String start = params.start() == null ? null : params.start().toString();
            String end = params.end() == null ? null : params.end().toString();
            Long durationMs = null;
            String metricsJson = null;
            if (payload != null) {
                // 窗口取结果 config 的解析值（end/start 缺省在执行期才落定）
                if (payload.get("config") instanceof Map<?, ?> cfg) {
                    Object cs = cfg.get("start");
                    Object ce = cfg.get("end");
                    if (cs != null) {
                        start = cs.toString();
                    }
                    if (ce != null) {
                        end = ce.toString();
                    }
                }
                if (payload.get("elapsed_ms") instanceof Number n) {
                    durationMs = n.longValue();
                }
                metricsJson = JSON.writeValueAsString(payload.get("stats"));
            }
            Map<String, String> revisions = job.revisions();
            String revisionsJson = revisions.isEmpty() ? null : JSON.writeValueAsString(revisions);
            runStore.insert(job.key(), userId, JSON.writeValueAsString(paramsPayload(params)),
                    params.strategyId(),
                    start == null ? null : java.time.LocalDate.parse(start),
                    end == null ? null : java.time.LocalDate.parse(end),
                    status, error, durationMs, metricsJson, revisionsJson);
            runStore.trimTo(userId, 50);
        } catch (RuntimeException | JacksonException e) {
            log.warn("backtest run record failed (best-effort): {}", e.getMessage());
        }
    }

    /** M150：请求价格口径串 → 枚举（请求层已校验，未知值退 qfq 不静默扩面）。 */
    private static PriceBasis priceBasisOf(BacktestRequests.StrategyParams params) {
        PriceBasis basis = PriceBasis.parse(params.priceBasis());
        return basis == null ? PriceBasis.QFQ : basis;
    }

    /** 请求参数 → JSON map（canonicalKeyPayload 字段集的 map 形状，可复现面）。 */
    static Map<String, Object> paramsPayload(BacktestRequests.StrategyParams p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("strategy_id", p.strategyId());
        m.put("symbols", p.symbols());
        m.put("start", p.start() == null ? null : p.start().toString());
        m.put("end", p.end() == null ? null : p.end().toString());
        m.put("matching", p.matching());
        m.put("entry_fill", p.effectiveEntryFill());
        m.put("exit_fill", p.effectiveExitFill());
        m.put("fees_pct", p.feesPct());
        m.put("commission_pct", p.commissionPct());
        m.put("stamp_tax_pct", p.stampTaxPct());
        m.put("slippage_bps", p.slippageBps());
        m.put("max_positions", p.maxPositions());
        m.put("max_exposure_pct", p.maxExposurePct());
        m.put("initial_capital", p.initialCapital());
        m.put("position_sizing", p.positionSizing());
        m.put("mode", p.mode());
        m.put("holding_days", p.holdingDays());
        m.put("asset_type", p.assetType());
        m.put("minute_fill", p.minuteFill());
        m.put("params", p.paramsMap());
        m.put("overrides", p.overridesMap());
        m.put("regime_filter", p.regimeJson());
        m.put("position_policy", p.positionPolicy());
        m.put("position_policy_params", p.positionPolicyParams());
        // M142：entry_filters 契约自述（结构化形态；未携带 null 与历史留痕同形）
        BacktestEntryFilters.EntryFilters ef = BacktestEntryFilters.parse(p.entryFiltersJson());
        m.put("entry_filters", ef == null ? null : ef.asMap());
        // M147：过滤数据版本（上游 filter_data_version；未携带 null 与历史留痕同形）
        m.put("filter_data_version", p.filterDataVersion());
        // M150：价格口径自述（qfq 为缺省；hfq 的复权基准见结果的 daily_price_basis 同键）
        m.put("price_basis", p.priceBasis() == null ? "qfq" : p.priceBasis());
        return m;
    }

    /** 策略路径执行（id → entry/exit 双清单，M2 信号通道语义）+ 结果负载装配。
     * userId 须由调用方在请求线程固化后传入（覆盖档纯文件 IO，工作线程安全）。 */
    private Map<String, Object> executeStrategy(BacktestRequests.StrategyParams params,
                                                BacktestEngine.ProgressListener progress,
                                                BooleanSupplier cancel, long userId) {
        ResolvedWindow window = resolveWindow(params.start(), params.end(), params.assetType());
        checkMinuteFillSupport(params, window);
        // 资产面路由（checkpoint §三十八）：etf → kline_etf_enriched 分表；
        // 价格口径（M150）：hfq 面板 qfq 四价 × total + 逐日 cum_t（整手回交易所口径）
        StrategyBacktestService.PanelData panel = marketView.load(
                params.symbols(), window.start(), window.end(), params.assetType(),
                priceBasisOf(params));
        MatcherConfig matcher = matcherOf(params);
        // M142：overlay 硬过滤逐策略解析（composite 自身 loud 拒，上游同文案）+
        // entry_filters 装门（asset_type / minute_fill 前置闸，上游 L1451-1461 同族）
        Set<String> extAvailable = Set.copyOf(extContext.availableColumns());
        BacktestExtFilterExe.ExtRunIndex extIndex = extFilters.index();
        BacktestEntryFilters.EntryFilters filters = BacktestEntryFilters.parse(params.entryFiltersJson());
        if (filters != null && filters.enabled()) {
            if (!"stock".equals(params.assetType()) || params.minuteFill()) {
                throw new BizException(BacktestRequests.ERR_PARAM,
                        "扩展回测过滤用于 A 股日线策略");
            }
        }
        StrategyBacktestService.StrategyBacktestRequest.Builder builder =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panel)
                        .registry(strategyRegistry)
                        .entryStrategies(params.strategyId())
                        .exitStrategies(params.strategyId())
                        .params(strategyParams(params))
                        .range(new StrategyBacktestService.Range(window.start(), window.end()))
                        .matcher(matcher)
                        // mode=full → independent 路径（TSP strategy.py L1633-1643：
                        // config.mode == "full" → simulate_independent_market_matrix）
                        .path("full".equalsIgnoreCase(params.mode())
                                ? StrategyBacktestService.Path.INDEPENDENT
                                : StrategyBacktestService.Path.PORTFOLIO)
                        .minuteFillLoader(params.minuteFill() ? minuteFillLoader() : null)
                        // composite 组合解析缝：组合 id 不在 registry，经组合库解析
                        .compositeLookup(id -> compositeStore.find(id).orElse(null))
                        // 评分覆盖档（checkpoint §三十）：META 截面分叠加用户档
                        .scoringOverrides(scoringOverrides(userId, List.of(params.strategyId())))
                        // M142：入场叠加门（M138 登记缝）+ 扩展列取值缝（惰性，无引用零 IO）
                        .entryOverlays(resolveEntryOverlays(userId, params.strategyId(), extAvailable))
                        .extLookup(extIndex::value);
        if (filters != null && filters.enabled()) {
            builder.extEntryGate(extFilters.gate(filters, tradingAxis(panel),
                    window.start(), window.end()));
        }
        StrategyBacktestService.StrategyBacktestRequest request = builder.build();
        long t0 = System.nanoTime();
        SimResult sim = StrategyBacktestService.run(request, progress, cancel);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        BuiltinStrategy strategy = compositeStore.find(params.strategyId()).isPresent()
                ? null : strategyRegistry.get(params.strategyId());
        Map<String, Object> result = assembleStrategyResult(params, window, matcher, sim,
                strategy, elapsedMs);
        if (strategy == null) {
            // composite 组合的 strategy_info：id/name/description + source/backend 标注
            CompositeStrategy combo =
                    compositeStore.find(params.strategyId()).orElseThrow();
            result.put("strategy_info", compositeInfo(combo, params, matcher));
        }
        return result;
    }

    /** 逐策略评分覆盖档装载（checkpoint §三十；上游 effective_scoring 的 override
     * 位。请求线程调用后经请求传入工作线程——工作线程无用户上下文）。 */
    private Map<String, Map<String, Object>> scoringOverrides(long userId, List<String> ids) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (String id : ids) {
            if (id != null && !out.containsKey(id)) {
                out.put(id, configExe.load(userId, id));
            }
        }
        return out;
    }

    /**
     * 入场叠加门逐策略解析（M142，M138 登记缝接线；上游 strategy.py:1468
     * 「叠加条件（每策略 overlay 硬过滤）：只 AND 进入场掩码」+ L1470 composite
     * 拒绝同语义）：策略路径顶层 id 经用户覆盖档解析 overlay_filter；composite
     * 自身 overlay loud 拒（domain 合并列在日循环后回填会吞掉前置门——静默无效
     * 比拒绝更糟），子策略 overlay 各自生效（与选股 composite 路径同构）。
     */
    private Map<String, EntryOverlay> resolveEntryOverlays(long userId, String strategyId,
                                                           Set<String> extAvailable) {
        Map<String, EntryOverlay> out = new LinkedHashMap<>();
        CompositeStrategy combo = compositeStore.find(strategyId).orElse(null);
        if (combo != null) {
            if (EntryOverlay.of(configExe.load(userId, strategyId), extAvailable).present()) {
                throw new BizException(BacktestRequests.ERR_PARAM, "叠加条件不支持 composite 策略");
            }
            for (CompositeStrategy.Child child : combo.children()) {
                addEntryOverlay(out, userId, child.strategyId(), extAvailable);
            }
            return out;
        }
        addEntryOverlay(out, userId, strategyId, extAvailable);
        return out;
    }

    /** 单策略 overlay 解析（未配置不入 Map——none() 恒等元零成本由域内短路）。 */
    private void addEntryOverlay(Map<String, EntryOverlay> out, long userId, String id,
                                 Set<String> extAvailable) {
        EntryOverlay overlay = EntryOverlay.of(configExe.load(userId, id), extAvailable);
        if (overlay.present()) {
            out.put(id, overlay);
        }
    }

    /** 面板交易日轴（市场级 entry_filters 的「上一交易日」来源；升序）。 */
    private static NavigableSet<LocalDate> tradingAxis(StrategyBacktestService.PanelData panel) {
        TreeSet<LocalDate> axis = new TreeSet<>();
        for (List<StrategyBar> bars : panel.barsBySymbol().values()) {
            for (StrategyBar bar : bars) {
                axis.add(bar.date());
            }
        }
        return axis;
    }

    /** 基础回测：entries/exits 直入编排（同一 matrix 引擎、同一结果装配）。
     * M142：entry_filters 装门 + csg_ 定义扩展列经 extLookup 缝求值。 */
    private Map<String, Object> executeBasic(BacktestRequests.StrategyParams params,
                                             List<String> entries, List<String> exits,
                                             Double stopLossPct, Integer maxHoldDays,
                                             CustomSignalLookup customLookup, long userId) {
        ResolvedWindow window = resolveWindow(params.start(), params.end(), params.assetType());
        StrategyBacktestService.PanelData panel = marketView.load(
                params.symbols(), window.start(), window.end(), params.assetType(),
                priceBasisOf(params));
        MatcherConfig matcher = MatcherConfig.builder()
                .matching(fill(params.matching()))
                .feesPct(params.feesPct())
                .slippageBps(params.slippageBps())
                .stopLossPct(stopLossPct)
                .maxHoldDays(maxHoldDays)
                .build();
        BacktestEntryFilters.EntryFilters filters = BacktestEntryFilters.parse(params.entryFiltersJson());
        StrategyBacktestService.StrategyBacktestRequest.Builder builder =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panel)
                        .registry(strategyRegistry)
                        .entryStrategies(entries.toArray(new String[0]))
                        .exitStrategies(exits.toArray(new String[0]))
                        .range(new StrategyBacktestService.Range(window.start(), window.end()))
                        .matcher(matcher)
                        .compositeLookup(id -> compositeStore.find(id).orElse(null))
                        // csg_ 自定义信号解析缝（checkpoint §二十一）：信号库声明式
                        // 定义逐窗口求值（builtin/组合/自定义三源同一掩码管线）
                        .customSignalLookup(customLookup)
                        // 评分覆盖档（checkpoint §三十）：META 截面分叠加用户档
                        .scoringOverrides(scoringOverrides(userId, entries))
                        // M142：扩展列取值缝（csg_ 定义 ext 引用；惰性，无引用零 IO）
                        .extLookup(extFilters.index()::value);
        if (filters != null && filters.enabled()) {
            if (!"stock".equals(params.assetType())) {
                throw new BizException(BacktestRequests.ERR_PARAM,
                        "扩展回测过滤用于 A 股日线策略");
            }
            builder.extEntryGate(extFilters.gate(filters, tradingAxis(panel),
                    window.start(), window.end()));
        }
        StrategyBacktestService.StrategyBacktestRequest request = builder.build();
        long t0 = System.nanoTime();
        SimResult sim = StrategyBacktestService.run(request);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        Map<String, Object> payload = assembleStrategyResult(params, window, matcher, sim,
                null, elapsedMs);
        payload.remove("strategy_info");
        payload.remove("factor_attribution");
        payload.remove("drawdown_curve");
        payload.remove("benchmark_curve");
        return payload;
    }

    // ── 解析与装配 ────────────────────────────────────────────────────

    record ResolvedWindow(LocalDate start, LocalDate end) {
    }

    /** end 缺省 = 本地最新交易日 → 今天；start 缺省 = end − DEFAULT_DAYS 自然日。
     * assetType 路由最新交易日取面（etf 面无分区 → 今天，同个股面冷启动语义）。 */
    private ResolvedWindow resolveWindow(LocalDate start, LocalDate end, String assetType) {
        LocalDate resolvedEnd = end;
        if (resolvedEnd == null) {
            resolvedEnd = marketViewLatestOrToday(assetType);
        }
        LocalDate resolvedStart = start != null ? start : resolvedEnd.minusDays(DEFAULT_DAYS);
        if (resolvedStart.isAfter(resolvedEnd)) {
            resolvedStart = resolvedEnd;
        }
        return new ResolvedWindow(resolvedStart, resolvedEnd);
    }

    private LocalDate marketViewLatestOrToday(String assetType) {
        LocalDate latest = marketView.latestDate(assetType);
        // TSP fbf9c8b76：A 股日期缺省用北京时间今日，不用 JVM 本地时区——
        // UTC 容器里 LocalDate.now() 在北京交易日 00:00–08:00 会差一天。
        return latest != null ? latest : MarketSessions.cnToday();
    }

    private static MatcherConfig matcherOf(BacktestRequests.StrategyParams params) {
        Map<String, Object> overrides = params.overridesMap();
        MatcherConfig.Builder builder = MatcherConfig.builder()
                .matching(fill(params.matching()))
                .entryFill(fill(params.effectiveEntryFill()))
                .exitFill(fill(params.effectiveExitFill()))
                .feesPct(params.feesPct())
                .commissionPct(params.commissionPct())
                .stampTaxPct(params.stampTaxPct())
                .slippageBps(params.slippageBps())
                .maxPositions(params.maxPositions())
                .maxExposurePct(params.maxExposurePct())
                .initialCapital(params.initialCapital())
                .positionSizing(sizingOf(params.positionSizing()))
                .minuteFill(params.minuteFill());
        // 策略化仓位（M152）：builtin 注册表解析 compute + params（parse 层已校验
        // id 与 mode 组合，此处 resolve 不会返回 null）
        if (MatcherConfig.PositionSizing.POLICY == sizingOf(params.positionSizing())
                && params.positionPolicy() != null) {
            builder.positionPolicyParams(params.positionPolicyParamsMap())
                    .positionPolicyCompute(BuiltinPositionPolicies.resolve(
                            params.positionPolicy(), params.positionPolicyParamsMap()));
        }
        Object scoreMin = overrides.get("score_min");
        Object scoreMax = overrides.get("score_max");
        if (scoreMin instanceof Number n) {
            builder.scoreMin(n.doubleValue());
        }
        if (scoreMax instanceof Number n) {
            builder.scoreMax(n.doubleValue());
        }
        return builder.build();
    }

    /** 仓位分配档位映射（M152：policy = 策略化仓位；未知值按缺省等权）。 */
    private static MatcherConfig.PositionSizing sizingOf(String value) {
        if ("score_weight".equals(value)) {
            return MatcherConfig.PositionSizing.SCORE_WEIGHT;
        }
        return "policy".equals(value) ? MatcherConfig.PositionSizing.POLICY
                : MatcherConfig.PositionSizing.EQUAL;
    }

    private static MatcherConfig.FillPolicy fill(String value) {
        if (value == null) {
            return MatcherConfig.FillPolicy.CLOSE_T;
        }
        return switch (value) {
            case "open_t+1" -> MatcherConfig.FillPolicy.OPEN_T_PLUS_1;
            case "signal_next_minute" -> MatcherConfig.FillPolicy.SIGNAL_NEXT_MINUTE;
            default -> MatcherConfig.FillPolicy.CLOSE_T;
        };
    }

    // ── minute_fill 运行期闸门 + 分钟K装载（上游 SSE error 前置的对偶） ── */

    /**
     * minute_fill 前置闸（TSP strategy_stream 分钟K精确回测门控同款）：
     * Pro+ 能力（kline.minute.batch）→ 403；本地分钟K覆盖回测起始日 → 400
     * （消息逐字对齐上游——用户可先「扩展分钟K历史」再跑，或缩小区间）。
     * 非 minute_fill 请求零开销直通。
     */
    private void checkMinuteFillSupport(BacktestRequests.StrategyParams params,
                                        ResolvedWindow window) {
        if (!params.minuteFill()) {
            return;
        }
        if (!tickFlow.hasCapability(TickFlowClient.CAP_KLINE_MINUTE_BATCH)) {
            throw new BizException("KLINE-403",
                    "分钟K精确回测需要 Pro+ 权限 (kline.minute.batch)");
        }
        LocalDate earliest = minuteRepo.earliestMinuteDate();
        if (earliest != null && window.start().isBefore(earliest)) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "本地分钟K历史最早到 " + earliest + ", 无法覆盖回测起始日 " + window.start()
                            + "。请先用「扩展分钟K历史」功能拉取更多数据, 或缩小回测区间。");
        }
    }

    /**
     * minute_fill 分钟K装载缝：分区惰性索引（同日只读一次分区文件）→
     * (symbol, date) 查行；无分区/无标的行返回 null → 引擎诚实退日K口径。
     */
    private BacktestEngine.MinuteFillLoader minuteFillLoader() {
        var indexByDate = minuteRepo.partitionIndexer();
        return (symbol, date) -> indexByDate.apply(date).get(symbol);
    }

    /** per-strategy 参数：请求 params JSON 的策略 id 键 → StrategyParams；缺省走 schema 默认。 */
    private Map<String, StrategyParams> strategyParams(BacktestRequests.StrategyParams params) {
        Map<String, Map<String, Object>> raw = params.paramsMap();
        if (raw.isEmpty()) {
            return Map.of();
        }
        Map<String, StrategyParams> out = new LinkedHashMap<>();
        raw.forEach((id, values) -> {
            var builtin = strategyRegistry.find(id);
            if (builtin.isPresent()) {
                out.put(id, StrategyParams.of(builtin.get().paramsSchema(), values));
                return;
            }
            // composite 组合参数（merge_mode / min_confirm）同链 fail-closed 校验
            compositeStore.find(id).ifPresent(combo ->
                    out.put(id, StrategyParams.of(combo.paramsSchema(), values)));
        });
        return out;
    }

    // ── 结果负载（StrategyBacktestResult 契约形状，snake_case 对齐 TSP） ── */

    private Map<String, Object> assembleStrategyResult(BacktestRequests.StrategyParams params,
                                                       ResolvedWindow window, MatcherConfig matcher,
                                                       SimResult sim, BuiltinStrategy strategy,
                                                       long elapsedMs) {
        String runId = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        List<Map<String, Object>> benchmarkCurve = benchmarkCurve(window);
        SimStats stats = withBenchmarkMetrics(sim, benchmarkCurve, params);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run_id", runId);
        payload.put("config", configPayload(params, window, matcher));
        payload.put("stats", statsPayload(stats));
        payload.put("equity_curve", equityPayload(sim.equityCurve()));
        payload.put("drawdown_curve", drawdownPayload(sim.drawdownCurve()));
        // M16-P2 基准对照曲线：kline_index_daily 真读（window ∩ 指数覆盖；指数
        // 无数据/断档 → 空表 fail-open，与上游 _build_benchmark_curve 同语义）
        payload.put("benchmark_curve", benchmarkCurve);
        payload.put("trades", tradesPayload(sim.trades()));
        payload.put("per_symbol_stats", perSymbolPayload(sim.perSymbolStats()));
        payload.put("strategy_info", strategy == null ? Map.of() : strategyInfo(strategy, params, matcher));
        payload.put("factor_attribution", null);
        payload.put("elapsed_ms", (double) elapsedMs);
        payload.put("error", null);
        return payload;
    }

    /**
     * 基准对照曲线（M16-P2）：对齐上游 {@code _build_benchmark_curve}——窗口内
     * 逐日指数收盘原值（<b>不归一化</b>：vendor 图以副轴画指数点位，见
     * StrategyNavChart.tsx:145-151 用 {@code close ?? value}），null/非正收盘剔除。
     * 读表异常/无数据 → 空表（fail-open，绝不造数）。
     */
    private List<Map<String, Object>> benchmarkCurve(ResolvedWindow window) {
        try {
            List<KlineRow> rows = indexKline.readDaily(BENCHMARK_SYMBOL,
                    window.start(), window.end());
            List<Map<String, Object>> out = new ArrayList<>();
            for (KlineRow row : rows) {
                double close = row.close();
                if (!Double.isFinite(close) || close <= 0) {
                    continue;
                }
                double rounded = NumericCompat.pyRound(close, 4);
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("date", row.date().toString());
                point.put("value", rounded);
                point.put("close", rounded);
                point.put("name", BENCHMARK_NAME);
                point.put("symbol", BENCHMARK_SYMBOL);
                out.add(point);
            }
            return out;
        } catch (RuntimeException e) {
            log.warn("benchmark curve load failed for {}: {}", BENCHMARK_SYMBOL, e.getMessage());
            return List.of();
        }
    }

    /**
     * 基准族指标（M16-P2）：仅 portfolio 路径（有逐日账户净值）计算；independent
     * 路径（mode=full，样本收益曲线有交易日缺口）指标不填——臆造精度即造数。
     */
    private SimStats withBenchmarkMetrics(SimResult sim, List<Map<String, Object>> benchmarkCurve,
                                          BacktestRequests.StrategyParams params) {
        SimStats stats = sim.stats();
        boolean portfolioPath = !"full".equalsIgnoreCase(params.mode());
        if (!portfolioPath || benchmarkCurve.isEmpty()
                || sim.equityCurve().size() < BenchmarkMetrics.MIN_ALIGN_DAYS) {
            return stats;
        }
        Map<String, Double> benchByDate = new LinkedHashMap<>();
        for (Map<String, Object> point : benchmarkCurve) {
            Object close = point.get("close");
            if (close instanceof Number num) {
                benchByDate.put((String) point.get("date"), num.doubleValue());
            }
        }
        List<String> dates = new ArrayList<>(sim.equityCurve().size());
        List<Double> values = new ArrayList<>(sim.equityCurve().size());
        for (SimResult.EquityPoint point : sim.equityCurve()) {
            dates.add(point.date());
            values.add(point.value());
        }
        SimStats.BenchmarkMetrics metrics =
                BenchmarkMetrics.compute(dates, values, benchByDate);
        return SimStats.builder()
                .mode(stats.mode()).fullKind(stats.fullKind()).error(stats.error())
                .nCandidates(stats.nCandidates()).nTrades(stats.nTrades())
                .nDays(stats.nDays()).avgDailyCandidates(stats.avgDailyCandidates())
                .avgReturn(stats.avgReturn()).medianReturn(stats.medianReturn())
                .winRate(stats.winRate()).profitFactor(stats.profitFactor())
                .best(stats.best()).worst(stats.worst()).avgDuration(stats.avgDuration())
                .totalReturn(stats.totalReturn()).annualReturn(stats.annualReturn())
                .maxDrawdown(stats.maxDrawdown()).sharpe(stats.sharpe()).sortino(stats.sortino())
                .calmar(stats.calmar()).avgPnl(stats.avgPnl()).avgWin(stats.avgWin())
                .avgLoss(stats.avgLoss()).medianPnl(stats.medianPnl())
                .avgHoldingDays(stats.avgHoldingDays()).finalEquity(stats.finalEquity())
                .initialCapital(stats.initialCapital()).avgExposure(stats.avgExposure())
                .maxExposure(stats.maxExposure())
                .mcMaxdd(stats.mcMaxddP50(), stats.mcMaxddP95())
                .pendingExitPositions(stats.pendingExitPositions())
                .marketMatrixShape(stats.marketMatrixShape())
                .execution(stats.execution())
                .returnDistribution(stats.returnDistribution())
                .exitReasonStats(stats.exitReasonStats())
                .maxConsecutiveLoss(stats.maxConsecutiveLoss())
                .periodReturns(stats.periodReturns())
                .drawdownSegments(stats.drawdownSegments())
                .benchmark(metrics)
                .build();
    }

    private Map<String, Object> configPayload(BacktestRequests.StrategyParams params,
                                              ResolvedWindow window, MatcherConfig matcher) {
        Map<String, Object> overrides = params.overridesMap();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("strategy_id", params.strategyId());
        config.put("symbols", params.symbols() == null || params.symbols().isEmpty()
                ? null : params.symbols());
        config.put("start", window.start().toString());
        config.put("end", window.end().toString());
        config.put("params", params.paramsMap());
        config.put("overrides", overrides);
        config.put("score_min", overrides.get("score_min"));
        config.put("score_max", overrides.get("score_max"));
        config.put("matching", params.matching());
        config.put("entry_fill", params.effectiveEntryFill());
        config.put("exit_fill", params.effectiveExitFill());
        boolean bothOpen = matcher.entryFill() == MatcherConfig.FillPolicy.OPEN_T_PLUS_1
                && matcher.exitFill() == MatcherConfig.FillPolicy.OPEN_T_PLUS_1;
        config.put("timing_mode", bothOpen ? "strict" : "custom");
        config.put("fees_pct", params.feesPct());
        config.put("commission_pct", params.commissionPct());
        config.put("stamp_tax_pct", params.stampTaxPct());
        config.put("slippage_bps", params.slippageBps());
        config.put("max_positions", params.maxPositions());
        config.put("max_exposure_pct", params.maxExposurePct());
        config.put("initial_capital", params.initialCapital());
        config.put("position_sizing", params.positionSizing());
        config.put("mode", params.mode());
        config.put("holding_days", params.holdingDays());
        config.put("minute_fill", params.minuteFill());
        config.put("regime_filter", params.regimeJson() == null ? null : params.regimeJson());
        // 上游 strategy.py config map 新增键（B 组 #16）：asset_type / position_policy
        config.put("asset_type", params.assetType());
        config.put("position_policy", params.positionPolicy());
        // M142：entry_filters 自述（上游 config.entry_filters 同位；未携带 null）
        BacktestEntryFilters.EntryFilters ef = BacktestEntryFilters.parse(params.entryFiltersJson());
        config.put("entry_filters", ef == null ? null : ef.asMap());
        return config;
    }

    /** SimStats → TSP stats dict（snake_case 键全量对齐；null 保留）。 */
    static Map<String, Object> statsPayload(SimStats s) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", s.mode());
        out.put("full_kind", s.fullKind());
        out.put("error", s.error());
        out.put("n_candidates", s.nCandidates());
        out.put("n_trades", s.nTrades());
        out.put("n_days", s.nDays());
        out.put("avg_daily_candidates", s.avgDailyCandidates());
        out.put("avg_return", s.avgReturn());
        out.put("median_return", s.medianReturn());
        out.put("win_rate", s.winRate());
        out.put("profit_factor", s.profitFactor());
        out.put("best", s.best());
        out.put("worst", s.worst());
        out.put("avg_duration", s.avgDuration());
        out.put("total_return", s.totalReturn());
        out.put("annual_return", s.annualReturn());
        out.put("max_drawdown", s.maxDrawdown());
        out.put("sharpe", s.sharpe());
        out.put("sortino", s.sortino());
        out.put("calmar", s.calmar());
        out.put("avg_pnl", s.avgPnl());
        out.put("avg_win", s.avgWin());
        out.put("avg_loss", s.avgLoss());
        out.put("median_pnl", s.medianPnl());
        out.put("avg_holding_days", s.avgHoldingDays());
        out.put("final_equity", s.finalEquity());
        out.put("initial_capital", s.initialCapital());
        out.put("avg_exposure", s.avgExposure());
        out.put("max_exposure", s.maxExposure());
        out.put("mc_maxdd_p50", s.mcMaxddP50());
        out.put("mc_maxdd_p95", s.mcMaxddP95());
        out.put("pending_exit_positions", s.pendingExitPositions());
        out.put("market_matrix_shape", s.marketMatrixShape());
        out.put("execution", s.execution());
        out.put("return_distribution", s.returnDistribution() == null ? null
                : s.returnDistribution().stream().map(b -> Map.of(
                        "range", b.range(), "count", b.count(), "ratio", b.ratio())).toList());
        // M16-P1 交易细分诊断（VT 吸收件2）：四扩展投影（snake_case 逐键）
        out.put("exit_reason_stats", s.exitReasonStats() == null ? null
                : s.exitReasonStats().stream().map(r -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("reason", r.reason());
                    row.put("count", r.count());
                    row.put("win_rate", r.winRate());
                    row.put("total_pnl_amount", r.totalPnlAmount());
                    row.put("avg_pnl_pct", r.avgPnlPct());
                    return row;
                }).toList());
        out.put("max_consecutive_loss", s.maxConsecutiveLoss());
        out.put("period_returns", s.periodReturns() == null ? null
                : s.periodReturns().stream().map(p -> Map.of(
                        "period", p.period(), "return_pct", p.returnPct())).toList());
        out.put("drawdown_segments", s.drawdownSegments() == null ? null
                : s.drawdownSegments().stream().map(d -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("peak_date", d.peakDate());
                    row.put("trough_date", d.troughDate());
                    row.put("recovery_date", d.recoveryDate());
                    row.put("depth_pct", d.depthPct());
                    return row;
                }).toList());
        // M16-P2 基准族指标（null 保留：客户端据此如实显示「样本不足/不适用」）
        SimStats.BenchmarkMetrics bm = s.benchmark();
        Map<String, Object> bench = new LinkedHashMap<>();
        bench.put("benchmark_return", bm == null ? null : bm.benchmarkReturn());
        bench.put("excess_return", bm == null ? null : bm.excessReturn());
        bench.put("beta", bm == null ? null : bm.beta());
        bench.put("tracking_error", bm == null ? null : bm.trackingError());
        bench.put("information_ratio", bm == null ? null : bm.informationRatio());
        bench.put("benchmark_coverage_days", bm == null ? null : bm.coverageDays());
        out.put("benchmark_metrics", bench);
        return out;
    }

    private static List<Map<String, Object>> equityPayload(List<SimResult.EquityPoint> curve) {
        List<Map<String, Object>> out = new ArrayList<>(curve.size());
        for (SimResult.EquityPoint point : curve) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("date", point.date());
            entry.put("value", point.value());
            entry.put("cash", point.cash());
            entry.put("positions", point.positions());
            entry.put("exposure", point.exposure());
            out.add(entry);
        }
        return out;
    }

    private static List<Map<String, Object>> drawdownPayload(List<SimResult.DatedValue> curve) {
        List<Map<String, Object>> out = new ArrayList<>(curve.size());
        for (SimResult.DatedValue point : curve) {
            out.add(Map.of("date", point.date(), "value", point.value()));
        }
        return out;
    }

    /** TradeRecord → TSP _trade_to_dict（snake_case 全字段）。 */
    static List<Map<String, Object>> tradesPayload(List<TradeRecord> trades) {
        List<Map<String, Object>> out = new ArrayList<>(trades.size());
        for (TradeRecord t : trades) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("symbol", t.symbol());
            entry.put("name", t.name());
            entry.put("entry_date", t.entryDate().toString());
            entry.put("exit_date", t.exitDate().toString());
            entry.put("entry_price", t.entryPrice());
            entry.put("exit_price", t.exitPrice());
            entry.put("pnl_pct", t.pnlPct());
            entry.put("duration", t.duration());
            entry.put("exit_reason", t.exitReason());
            entry.put("shares", t.shares());
            entry.put("lots", t.lots());
            entry.put("position_pct", t.positionPct());
            entry.put("entry_value", t.entryValue());
            entry.put("exit_value", t.exitValue());
            entry.put("pnl_amount", t.pnlAmount());
            entry.put("entry_score", t.entryScore());
            entry.put("entry_signal_date", t.entrySignalDate() == null ? null : t.entrySignalDate().toString());
            entry.put("exit_signal_date", t.exitSignalDate() == null ? null : t.exitSignalDate().toString());
            entry.put("blocked_exit_days", t.blockedExitDays());
            entry.put("entry_signal_id", t.entrySignalId());
            entry.put("exit_signal_id", t.exitSignalId());
            out.add(entry);
        }
        return out;
    }

    private static List<Map<String, Object>> perSymbolPayload(List<SimResult.SymbolStats> stats) {
        List<Map<String, Object>> out = new ArrayList<>(stats.size());
        for (SimResult.SymbolStats s : stats) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("symbol", s.symbol());
            entry.put("n_trades", s.nTrades());
            entry.put("total_return", s.totalReturn());
            entry.put("win_rate", s.winRate());
            entry.put("best", s.best());
            entry.put("worst", s.worst());
            out.add(entry);
        }
        return out;
    }

    /** strategy_info（契约核心键；source/execution_backend 为 TSP 策略系统字段，本仓无此面 → 常量）。 */
    private static Map<String, Object> strategyInfo(BuiltinStrategy strategy,
                                                    BacktestRequests.StrategyParams params,
                                                    MatcherConfig matcher) {
        Map<String, Object> overrides = params.overridesMap();
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("id", strategy.id());
        info.put("name", strategy.name());
        info.put("description", strategy.description());
        info.put("entry_signals", List.of(strategy.id()));
        info.put("exit_signals", List.of(strategy.id()));
        info.put("stop_loss", matcher.stopLossPct());
        info.put("take_profit", matcher.takeProfitPct());
        info.put("trailing_stop", matcher.trailingStopPct());
        info.put("trailing_take_profit_activate", matcher.trailingTakeProfitActivatePct());
        info.put("trailing_take_profit_drawdown", matcher.trailingTakeProfitDrawdownPct());
        info.put("max_hold_days", matcher.maxHoldDays());
        info.put("score_min", overrides.get("score_min"));
        info.put("score_max", overrides.get("score_max"));
        info.put("source", "builtin_java");
        info.put("execution_backend", "matrix_native");
        return info;
    }

    /** composite 组合的 strategy_info（builtin 形状同构；source/backend 标注 composite）。 */
    private static Map<String, Object> compositeInfo(
            CompositeStrategy combo,
            BacktestRequests.StrategyParams params,
            MatcherConfig matcher) {
        Map<String, Object> overrides = params.overridesMap();
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("id", combo.id());
        info.put("name", combo.name());
        info.put("description", combo.description());
        info.put("entry_signals", List.of(combo.id()));
        info.put("exit_signals", List.of(combo.id()));
        info.put("stop_loss", matcher.stopLossPct());
        info.put("take_profit", matcher.takeProfitPct());
        info.put("trailing_stop", matcher.trailingStopPct());
        info.put("trailing_take_profit_activate", matcher.trailingTakeProfitActivatePct());
        info.put("trailing_take_profit_drawdown", matcher.trailingTakeProfitDrawdownPct());
        info.put("max_hold_days", matcher.maxHoldDays());
        info.put("score_min", overrides.get("score_min"));
        info.put("score_max", overrides.get("score_max"));
        info.put("source", "composite");
        info.put("execution_backend", "composite");
        info.put("children", combo.children().stream()
                .map(child -> Map.of("strategy_id", child.strategyId(),
                        "weight", child.weight()))
                .toList());
        return info;
    }
}
