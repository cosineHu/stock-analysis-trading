package com.cosine.stock.app.screener;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.market.executor.ExtColumns;
import com.cosine.stock.app.market.executor.ExtEvaluationContext;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.app.valuation.ValuationQueryExe;
import com.cosine.stock.app.valuation.ValuationRefreshExe;
import com.cosine.stock.app.strategy.StrategyConfigExe;
import com.cosine.stock.domain.signal.EntryOverlay;
import com.cosine.stock.domain.signal.SignalConditionEvaluator;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeMerge;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyMetaCatalog;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.StrategyScorer;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.screener.ScreenerRunRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * 精筛 + 两阶段编排入口（票 M2-07 第二阶段）：
 * <ol>
 *   <li>{@link ScreenerStage1Exe} 初筛（候选池规模可控）；</li>
 *   <li>逐候选经 {@link ScreenerMarketView} 构造 {@link StrategyWindow}
 *       （票06 golden 同一构造路径，{@link com.cosine.stock.domain.strategy.F32}
 *       float32 口径在窗口取值侧生效）；</li>
 *   <li>{@link BuiltinStrategy#evaluate} / {@link CrossSectionalStrategy#evaluateCrossSection}
 *       评估 → 汇总命中行 → {@link ScreenerRunResult}；</li>
 *   <li>成功运行（数据就绪）写 screener_runs 快照并失效查询 LRU（DB 是事实源）。</li>
 * </ol>
 *
 * <p><b>快照写语义 = 追加插入 + 查询取最新</b>（而非当日覆盖）：today_ever
 * 「当日任何一次运行命中的并集」要求当日历史运行可回放；「当日最新一次」由
 * created_at 倒序查询保证（ScreenerRunRepository）。数据未就绪（as_of 分区缺失/
 * 为空）的空转<b>不落快照</b>——它不构成缓存事实，落了反而把用户缓存日污染成
 * 无数据日。
 *
 * <p><b>/run conditions DSL 范围（有意收窄，兼容 TSP polars_expr/SQL 条件的子集）</b>：
 * 每条条件为「字段 + 比较符 + 阈值」三元式（如 {@code "close > 20"}、
 * {@code "amount >= 5e8"}、{@code "consecutive_limit_ups >= 2"}），字段表见
 * {@link ScreenerFields}，比较符 {@code > >= < <= == !=}（别名 gt/ge/lt/le/eq/ne/
 * =/&lt;&gt; 同义）；多条条件 AND 合并；<b>conditions 为空 → 0 行结果</b>（TSP
 * 同语义，不评估不落快照）。不支持 TSP 的任意 SQL/polars 表达式（跨列
 * 算术、函数调用、shift 引用等）——这类需求属策略引擎（run_preset）而非条件选股。
 */
@Component
public class ScreenerRunExe {

    /** 自定义条件选股在 screener_runs.strategy_key 的约定键。 */
    public static final String CUSTOM_KEY = "custom";

    /**
     * preset 运行行数上限（TSP builtin META limit 缺省 100；Java 侧 META 元数据
     * 未接线前的合理默认，见 ScreenerTspController /strategies）。
     */
    public static final int PRESET_ROW_LIMIT = 100;

    /** 自定义条件运行缺省行数（TSP CustomRequest limit 缺省 30）。 */
    public static final int DEFAULT_CUSTOM_LIMIT = 30;

    /** 自定义条件运行行数上界（单请求 rows 有界，票07 评审；超出静默 clamp）。 */
    public static final int MAX_CUSTOM_LIMIT = 1000;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 两阶段运行结果（asOf 为 ISO 日期串；无数据降级时可为 null；dataNotReady
     * 非空 = 部分数据面未就绪仍降级完成，契约形状的超集键 data_not_ready）。 */
    public record ScreenerRunResult(String asOf, String strategy, List<Map<String, Object>> rows,
                                    int total, long elapsedMs, List<String> dataNotReady) {

        public ScreenerRunResult(String asOf, String strategy, List<Map<String, Object>> rows,
                                 int total, long elapsedMs) {
            this(asOf, strategy, rows, total, elapsedMs, List.of());
        }
    }

    /**
     * 估值维度上下文（票 M2-08）：/run 条件引用估值列时的一次性装载。视图缺失
     * （无观测）→ null → 条件求值 NaN fail-closed；{@code *_pct} 列只在被
     * 条件/order_by 引用时才计算分位（历史查询按视图内缓存）。
     */
    private record ValuationContext(Map<String, ValuationQueryExe.ValuationView> views,
                                    Set<String> referenced) {

        static final ValuationContext EMPTY =
                new ValuationContext(Map.of(), Set.of());

        /** 估值列取值；null = 不可用（未引用的分位列也归此类，不臆造）。 */
        Double value(String symbol, String column) {
            if (column.endsWith("_pct") && !referenced.contains(column)) {
                return null;
            }
            var view = views.get(symbol);
            return view == null ? null : view.column(column);
        }
    }

    private final ScreenerStage1Exe stage1Exe;
    private final ScreenerMarketView marketView;
    private final ScreenerRunRepository runRepository;
    private final ScreenerQueryExe queryExe;
    private final UserContextResolver userContext;
    private final StrategyRegistry registry;
    private final ValuationQueryExe valuationQuery;
    private final ValuationRefreshExe valuationRefresh;
    private final CompositeStrategyStore compositeStore;
    private final StrategyConfigExe configExe;
    private final ExtEvaluationContext extContext;

    public ScreenerRunExe(ScreenerStage1Exe stage1Exe,
                          ScreenerMarketView marketView,
                          ScreenerRunRepository runRepository,
                          ScreenerQueryExe queryExe,
                          UserContextResolver userContext,
                          StrategyRegistry registry,
                          ValuationQueryExe valuationQuery,
                          ValuationRefreshExe valuationRefresh,
                          CompositeStrategyStore compositeStore,
                          StrategyConfigExe configExe,
                          ExtEvaluationContext extContext) {
        this.stage1Exe = stage1Exe;
        this.marketView = marketView;
        this.runRepository = runRepository;
        this.queryExe = queryExe;
        this.userContext = userContext;
        this.registry = registry;
        this.compositeStore = compositeStore;
        this.valuationQuery = valuationQuery;
        this.valuationRefresh = valuationRefresh;
        this.configExe = configExe;
        this.extContext = extContext;
    }

    // ---------------------------------------------------------- preset 运行

    /** preset 策略运行（run_preset 端点入口；缺省个股面）。 */
    public ScreenerRunResult runPreset(String strategyId, Collection<String> pool, LocalDate asOf) {
        return runPreset(strategyId, pool, asOf, ScreenerStage1Exe.ASSET_STOCK);
    }

    /**
     * preset 策略运行（asset_type 路由求值资产面，checkpoint §三十五）：
     * 不设策略级硬门（上游 run_preset 同——对 ETF 面跑 stock-only 策略 =
     * 连板等股票域条件不可满足自然 0 行，非造数）。
     */
    public ScreenerRunResult runPreset(String strategyId, Collection<String> pool, LocalDate asOf,
                                       String assetType) {
        // composite 组合先行解析（组合 id 不在 registry）：子策略共享同一候选集
        // 与窗口（上游 _run_composite_strategy 共享 context 同构），融合口径见
        // {@link com.cosine.stock.domain.strategy.CompositeMerge#mergeResults}
        var combo = compositeStore.find(strategyId);
        if (combo.isPresent()) {
            return runComposite(combo.get(), pool, asOf, assetType);
        }
        BuiltinStrategy strategy = registry.find(strategyId)
                .orElseThrow(() -> new BizException("SCREENER-001", "unknown strategy id: " + strategyId));
        StrategyParams params = mergedParams(strategy.id(), strategy.paramsSchema(),
                userContext.currentUserId());
        ScreenerStage1Exe.Stage1Result stage1 = stage1Exe.select(asOf, pool, assetType);
        return runStrategy(strategy, params, stage1, windowsFor(stage1, assetType),
                userContext.currentUserId());
    }

    /**
     * composite 组合选股运行：子策略各跑同一 stage1 候选集 → 按 symbol 聚合
     * {@code mergeResults}（排名归一加权融合 + 并/交准入）→ 行取首个命中子的
     * 展示字段 + 融合分（上游 _run_composite_strategy 展示行同构）。
     */
    private ScreenerRunResult runComposite(CompositeStrategy combo,
                                           Collection<String> pool, LocalDate asOf,
                                           String assetType) {
        ScreenerStage1Exe.Stage1Result stage1 = stage1Exe.select(asOf, pool, assetType);
        return runCompositeForBatch(combo, stage1, windowsFor(stage1, assetType),
                userContext.currentUserId());
    }

    /**
     * composite 批量运行（run_all 组合环，checkpoint §二十五）：共享批量层
     * 已装配的候选集与窗口（单跑 windowsFor / 批量 windowsForBatch 同一构造
     * 路径——候选集对所有策略相同，窗口批量层只装配一次）。userId 须由调用方
     * 在<b>请求线程</b>解析后传入（批量工作线程无 SecurityContext）。
     */
    public ScreenerRunResult runCompositeForBatch(CompositeStrategy combo,
                                                  ScreenerStage1Exe.Stage1Result stage1,
                                                  Map<String, List<StrategyBar>> windows,
                                                  long userId) {
        long t0 = System.nanoTime();
        if (!stage1.ready()) {
            // 优雅降级同 builtin 路径：enriched 未就绪 → 0 行，不落快照
            return new ScreenerRunResult(iso(stage1.asOf()), combo.id(), List.of(), 0,
                    elapsedMs(t0));
        }
        StrategyParams comboParams = mergedParams(combo.id(), combo.paramsSchema(), userId);
        List<Map<String, Double>> childScores = new ArrayList<>();
        double[] weights = new double[combo.children().size()];
        Map<String, Map<String, Object>> rowBySymbol = new LinkedHashMap<>();
        for (int i = 0; i < combo.children().size(); i++) {
            var child = combo.children().get(i);
            weights[i] = child.weight();
            BuiltinStrategy strategy = registry.find(child.strategyId())
                    .orElseThrow(() -> new BizException("SCREENER-001",
                            "组合子策略不可用: " + child.strategyId()));
            // M138：子策略各自覆盖档（含 overlay_filter）——每子策略一次装载
            Map<String, Object> childOverrides = configExe.load(userId, child.strategyId());
            EntryOverlay childOverlay = resolveOverlay(child.strategyId(), childOverrides);
            List<Map<String, Object>> rows = evaluate(strategy,
                    StrategyParams.defaults(strategy.paramsSchema()), stage1, windows,
                    childOverlay, childOverrides,
                    overlayExtSnapshot(stage1.asOf(), childOverlay));
            Map<String, Double> scores = new LinkedHashMap<>();
            for (Map<String, Object> row : rows) {
                String symbol = String.valueOf(row.get("symbol"));
                scores.put(symbol, row.get("score") instanceof Number n
                        ? n.doubleValue() : null);
                // 展示行：首个命中子的字段（融合分统一覆写）
                rowBySymbol.putIfAbsent(symbol, row);
            }
            childScores.add(scores);
        }
        Map<String, Double> fused = CompositeMerge.mergeResults(
                childScores, weights,
                comboParams.string("merge_mode"), comboParams.integer("min_confirm"));
        List<Map<String, Object>> mergedRows = new ArrayList<>();
        fused.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .forEach(entry -> {
                    Map<String, Object> row = rowBySymbol.get(entry.getKey());
                    if (row == null) {
                        return;   // 无展示字段的命中子（理论不可达：命中必有行）
                    }
                    Map<String, Object> merged = new LinkedHashMap<>(row);
                    merged.put("score", entry.getValue());
                    mergedRows.add(merged);
                });
        List<Map<String, Object>> rows = mergedRows.size() > PRESET_ROW_LIMIT
                ? new ArrayList<>(mergedRows.subList(0, PRESET_ROW_LIMIT)) : mergedRows;
        ScreenerRunResult result = new ScreenerRunResult(
                iso(stage1.asOf()), combo.id(), rows, rows.size(), elapsedMs(t0));
        persist(combo.id(), comboParams.asMap(), result, userId);
        return result;
    }

    /**
     * 已就绪初筛 + 预装配窗口上的策略运行（run_all 批量路径：候选集对所有策略
     * 相同，窗口在批量层只装配一次后传入）。userId 须由调用方在<b>请求线程</b>
     * 解析后传入——批量工作线程无 SecurityContext，{@link UserContextResolver}
     * 在其上不可用；参数 = 默认值 + 该用户覆盖（checkpoint §二十七，覆盖档
     * 读取为纯文件 IO，工作线程安全）。
     */
    public ScreenerRunResult runPreset(BuiltinStrategy strategy, ScreenerStage1Exe.Stage1Result stage1,
                                       Map<String, List<StrategyBar>> windows,
                                       long userId) {
        return runStrategy(strategy,
                mergedParams(strategy.id(), strategy.paramsSchema(), userId),
                stage1, windows, userId);
    }

    private ScreenerRunResult runStrategy(BuiltinStrategy strategy, StrategyParams params,
                                          ScreenerStage1Exe.Stage1Result stage1,
                                          Map<String, List<StrategyBar>> windows,
                                          long userId) {
        long t0 = System.nanoTime();
        if (!stage1.ready()) {
            // 优雅降级：enriched 未就绪 → 0 行结果，不落快照（javadoc「写语义」）
            return new ScreenerRunResult(iso(stage1.asOf()), strategy.id(), List.of(), 0, elapsedMs(t0));
        }
        // M138：覆盖档一次装载三用（门 / META 评分 / 快照自述）——解析失败
        // SCREENER-002 loud fail（与 params 覆盖同错误族）。
        Map<String, Object> overrides = configExe.load(userId, strategy.id());
        EntryOverlay overlay = resolveOverlay(strategy.id(), overrides);
        // M140：overlay 扩展列截面（无引用零成本；有引用严格 PIT 装载一次）
        var extSnapshot = overlayExtSnapshot(stage1.asOf(), overlay);
        List<Map<String, Object>> rows = evaluate(strategy, params, stage1, windows, overlay,
                overrides, extSnapshot);
        ScreenerRunResult result = new ScreenerRunResult(
                iso(stage1.asOf()), strategy.id(), rows, rows.size(), elapsedMs(t0));
        persist(strategy.id(), snapshotParams(params, overlay), result, userId);
        return result;
    }

    /**
     * overlay 解析（配置损坏 → SCREENER-002，message 与 params 覆盖同族）。
     * M140：白名单并入本站可评估扩展列（{@code ExtEvaluationContext
     * .availableColumns()}）——overlay 条件从此可引用扩展时序列。
     */
    private EntryOverlay resolveOverlay(String strategyId, Map<String, Object> overrides) {
        try {
            return EntryOverlay.of(overrides,
                    Set.copyOf(extContext.availableColumns()));
        } catch (IllegalArgumentException e) {
            throw new BizException("SCREENER-002",
                    "strategy override overlay_filter invalid: " + strategyId + ": " + e.getMessage());
        }
    }

    /**
     * overlay 扩列截面装载（M140）：无扩展引用 → 空（零成本）；有引用 → 反查
     * （白名单快照与目录间可能漂移，未知列 SCREENER-002 loud——与解析失败同族）
     * + 严格 PIT 截面装载一次。
     */
    private ExtEvaluationContext.ExtSnapshot
            overlayExtSnapshot(LocalDate asOf, EntryOverlay overlay) {
        if (overlay.extColumns().isEmpty()) {
            return ExtEvaluationContext.ExtSnapshot.empty();
        }
        var resolved = extContext.resolve(overlay.extColumns());
        if (!resolved.unknown().isEmpty()) {
            throw new BizException("SCREENER-002", "strategy override overlay_filter invalid: 扩展列不可用: "
                    + String.join(", ", resolved.unknown()));
        }
        return extContext.load(asOf, resolved.known());
    }

    /**
     * 运行快照 params（M138）：params 之外并入 overlay_filter 条件组——同
     * strategy id 不同覆盖的运行由此可自述（未配置不落键，与历史快照同形）。
     */
    private Map<String, Object> snapshotParams(StrategyParams params, EntryOverlay overlay) {
        List<Map<String, Object>> overlayMaps = overlay.conditionsAsMaps();
        if (overlayMaps == null) {
            return params.asMap();
        }
        Map<String, Object> snapshot = new LinkedHashMap<>(params.asMap());
        snapshot.put("overlay_filter", overlayMaps);
        return snapshot;
    }

    // ----------------------------------------------------- 自定义条件运行

    /**
     * 自定义条件选股（/run 端点入口；strategy = null，DSL 范围见类注释）。
     * TSP 语义对齐：候选只做 pool 过滤 + 停牌防御（<b>不套 preset 的
     * basic_filter 粗滤</b>，见 {@link ScreenerStage1Exe#selectRaw}）；conditions
     * 为空 → 0 行结果（不评估、不落快照）。limit clamp 到 [0, {@link #MAX_CUSTOM_LIMIT}]。
     *
     * <p><b>估值维度（票 M2-08）</b>：条件/order_by 引用估值列
     * （{@link ScreenerFields#VALUATION_COLUMNS}）时一次性装载估值视图逐行装饰；
     * 缓存陈旧 → 触发异步单飞刷新（不阻塞本运行）并在结果标注
     * {@code data_not_ready=["valuation"]}；无观测 → NaN fail-closed 不命中。
     */
    /** 自定义条件选股（缺省个股面）。 */
    public ScreenerRunResult runConditions(List<String> conditions, String orderBy, Integer limit,
                                           Collection<String> pool, LocalDate asOf) {
        return runConditions(conditions, orderBy, limit, pool, asOf, ScreenerStage1Exe.ASSET_STOCK);
    }

    /** 同上（asset_type 路由求值资产面，checkpoint §三十五）。 */
    public ScreenerRunResult runConditions(List<String> conditions, String orderBy, Integer limit,
                                           Collection<String> pool, LocalDate asOf,
                                           String assetType) {
        long t0 = System.nanoTime();
        List<ScreenerFields.Condition> parsed = parseConditions(conditions);
        if (parsed.isEmpty()) {
            // TSP 同语义：无条件 → 0 行（as_of 回显；不落快照）
            return new ScreenerRunResult(iso(stage1Exe.resolveAsOf(asOf, assetType)), null,
                    List.of(), 0, elapsedMs(t0));
        }
        Comparator<Map<String, Object>> ordering = parseOrderBy(orderBy);
        int capped = clampLimit(limit);

        // M140：ext_ 扩展列引用检测 → 反查（未知列 SCREENER-008 loud——静默
        // NaN 等于悄悄放宽条件，上游 field_columns 校验同纪律）
        var extResolved = extContext.resolve(extColumnsReferenced(parsed, orderBy));
        if (!extResolved.unknown().isEmpty()) {
            throw new BizException("SCREENER-008", "unknown ext column: "
                    + String.join(", ", extResolved.unknown()) + "（可用扩展列见扩展数据管理面）");
        }

        ScreenerStage1Exe.Stage1Result stage1 = stage1Exe.selectRaw(asOf, pool, assetType);
        Set<String> referencedValuation = stage1.ready()
                ? valuationColumnsReferenced(parsed, orderBy)
                : Set.of();
        ValuationContext ctx = ValuationContext.EMPTY;
        List<String> dataNotReady = List.of();
        if (!referencedValuation.isEmpty()) {
            if (valuationQuery.stale()) {
                // 陈旧 → 异步单飞刷新 + 降级标注；本运行用当前缓存完成（AC4 不阻塞）
                valuationRefresh.refreshAsync(stage1.candidates().stream()
                        .map(ScreenerStage1Exe.Candidate::symbol).toList());
                dataNotReady = List.of("valuation");
            }
            ctx = new ValuationContext(valuationQuery.views(stage1.candidates().stream()
                    .map(ScreenerStage1Exe.Candidate::symbol).toList()), referencedValuation);
        }
        // M140：扩展列严格 PIT 截面（分区恰为 as_of；缺席全 NaN fail-closed）
        var extSnapshot = extContext.load(stage1.asOf(), extResolved.known());
        if (!extResolved.known().isEmpty() && extSnapshot.isEmpty()) {
            // 全列无值（分区缺席/表空）→ 降级标注（valuation 同族诚实面）
            dataNotReady = dataNotReady.isEmpty()
                    ? List.of("ext_data") : concat(dataNotReady, "ext_data");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        if (stage1.ready()) {
            Map<String, List<StrategyBar>> windows = windowsFor(stage1, assetType);
            for (ScreenerStage1Exe.Candidate candidate : stage1.candidates()) {
                var bars = windows.get(candidate.symbol());
                if (bars == null || bars.isEmpty()) {
                    continue;
                }
                StrategyWindow window =
                        ScreenerMarketView.alignedWindow(candidate.symbol(), bars, stage1.asOf());
                if (window == null) {
                    continue;   // 当日停牌/缺口 → 非评估日标的
                }
                var bar = window.latest();
                boolean hit = true;
                for (ScreenerFields.Condition condition : parsed) {
                    if (!condition.test(evaluate(condition, candidate.symbol(), bar, ctx,
                            extSnapshot))) {
                        hit = false;
                        break;
                    }
                }
                if (hit) {
                    Map<String, Object> row = ScreenerRows.row(candidate.symbol(), bar);
                    decorateValuation(row, candidate.symbol(), ctx);
                    decorateExt(row, candidate.symbol(), extSnapshot, extResolved.known().keySet());
                    rows.add(row);
                }
            }
            if (ordering != null) {
                rows.sort(ordering);
            }
            if (rows.size() > capped) {
                rows = new ArrayList<>(rows.subList(0, capped));
            }
        }
        ScreenerRunResult result = new ScreenerRunResult(
                iso(stage1.asOf()), null, rows, rows.size(), elapsedMs(t0), dataNotReady);
        if (stage1.ready()) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("conditions", conditions == null ? List.of() : conditions);
            if (orderBy != null) {
                params.put("order_by", orderBy);
            }
            params.put("limit", capped);
            persist(CUSTOM_KEY, params, result, userContext.currentUserId());
        }
        return result;
    }

    /**
     * 条件求值：估值列走估值视图，<b>ext_ 扩展列走扩展截面</b>（M140，严格 PIT
     * 快照，缺格 NaN），bar 列走字段表；null/NaN → fail-closed（NaN 参与比较
     * 恒 false，不补零）。
     */
    private static double evaluate(ScreenerFields.Condition condition, String symbol,
                                   StrategyBar bar,
                                   ValuationContext ctx,
                                   ExtEvaluationContext.ExtSnapshot extSnapshot) {
        if (ScreenerFields.VALUATION_COLUMNS.contains(condition.column())) {
            Double v = ctx.value(symbol, condition.column());
            return v == null ? Double.NaN : v;
        }
        if (ExtColumns.isExtColumn(condition.column())) {
            return extSnapshot.value(symbol, condition.column());
        }
        return ScreenerFields.value(bar, condition.column());
    }

    /** 行装饰：估值列全量透出（无观测 null 保留；未引用的分位列恒 null）。 */
    private static void decorateValuation(Map<String, Object> row, String symbol,
                                          ValuationContext ctx) {
        for (String column : ScreenerFields.VALUATION_COLUMNS) {
            Double v = ctx.value(symbol, column);
            row.put(column, v == null ? null : v);
        }
    }

    /**
     * 行装饰（M140）：被引用的扩展列以<b>合成列名原键</b>透出——行里看到的值就是
     * 条件用的值（自洽优先；上游 display 键 {@code id__field} 由 ext_columns
     * 投影通道另行透出）。缺格 null（NaN→null，与估值列同形）。
     */
    private static void decorateExt(Map<String, Object> row, String symbol,
                                    ExtEvaluationContext.ExtSnapshot extSnapshot,
                                    Set<String> referencedColumns) {
        for (String column : referencedColumns) {
            double v = extSnapshot.value(symbol, column);
            row.put(column, Double.isNaN(v) ? null : v);
        }
    }

    /** 条件与 order_by 中被引用的估值列（去重保序；空 = 本运行不涉估值维度）。 */
    private static Set<String> valuationColumnsReferenced(List<ScreenerFields.Condition> parsed,
                                                          String orderBy) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (ScreenerFields.Condition condition : parsed) {
            if (ScreenerFields.VALUATION_COLUMNS.contains(condition.column())) {
                out.add(condition.column());
            }
        }
        if (orderBy != null && !orderBy.isBlank()) {
            String text = orderBy.trim().toLowerCase(Locale.ROOT);
            if (text.startsWith("-")) {
                text = text.substring(1);
            }
            text = text.replaceFirst(":(asc|desc)$", "").trim();
            if (ScreenerFields.VALUATION_COLUMNS.contains(text)) {
                out.add(text);
            }
        }
        return out;
    }

    /** 条件与 order_by 中被引用的 ext_ 扩展列（去重保序；反查存在性由调用方裁决）。 */
    private static Set<String> extColumnsReferenced(List<ScreenerFields.Condition> parsed,
                                                    String orderBy) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (ScreenerFields.Condition condition : parsed) {
            if (ExtColumns.isExtColumn(condition.column())) {
                out.add(condition.column());
            }
        }
        if (orderBy != null && !orderBy.isBlank()) {
            String text = orderBy.trim().toLowerCase(Locale.ROOT);
            if (text.startsWith("-")) {
                text = text.substring(1);
            }
            text = text.replaceFirst(":(asc|desc)$", "").trim();
            if (ExtColumns.isExtColumn(text)) {
                out.add(text);
            }
        }
        return out;
    }

    /** 标的绑定截面值源（每窗口一个轻量 lambda；空快照值恒 NaN）。 */
    private static SignalConditionEvaluator.ExtValues extValuesFor(
            ExtEvaluationContext.ExtSnapshot snapshot,
            String symbol) {
        return column -> snapshot.value(symbol, column);
    }

    private static List<String> concat(List<String> base, String extra) {
        List<String> out = new ArrayList<>(base);
        out.add(extra);
        return out;
    }

    private static int clampLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_CUSTOM_LIMIT;
        }
        return Math.max(0, Math.min(limit, MAX_CUSTOM_LIMIT));
    }

    // ------------------------------------------------------------- 评估核心

    /**
     * 精筛评估：候选窗口（symbol 升序、末日对齐 as_of）→ 策略信号 → 命中行
     * （全列透出 + score）。preset 行序：<b>全带评分按分降序</b>（TSP
     * order_by=score 默认；稳定排序并列保持 symbol 升序），否则 symbol 升序；
     * 行数截 PRESET_ROW_LIMIT（评分在截断前于全命中集上算截面——上游 universe
     * 同口径）。windows 由调用方装配（批量路径只装配一次）。
     *
     * <p><b>评分接线（checkpoint §二十九）</b>：META 种子 scoring + 用户覆盖档
     * （{@link StrategyScorer#effectiveScoring}）非空时，命中行按截面归一加权
     * 打分并覆写策略自带分（上游矩阵分同语义）；评分字段缺档/非有限 → 该行
     * 零分 fail-closed（零臆造）。
     */
    private List<Map<String, Object>> evaluate(BuiltinStrategy strategy, StrategyParams params,
                                               ScreenerStage1Exe.Stage1Result stage1,
                                               Map<String, List<StrategyBar>> windows,
                                               EntryOverlay overlay,
                                               Map<String, Object> overrides,
                                               ExtEvaluationContext.ExtSnapshot extSnapshot) {
        List<ScreenerStage1Exe.Candidate> candidates = stage1.candidates();
        List<StrategyWindow> aligned = new ArrayList<>(candidates.size());
        for (ScreenerStage1Exe.Candidate candidate : candidates) {
            var bars = windows.get(candidate.symbol());
            if (bars == null || bars.isEmpty()) {
                continue;
            }
            StrategyWindow window = ScreenerMarketView.prefixWindow(candidate.symbol(), bars, stage1.asOf());
            if (!window.isEmpty() && window.latest().date().equals(stage1.asOf())) {
                aligned.add(window);
            }
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        // M138：overlay_filter 覆盖 → 运行链真语义（Stage 2.5 硬过滤，上游
        // engine.py:1127「策略过滤之后、评分之前」）——门在 appendHit 处 AND 进
        // entry，先于 applyMetaScoring 与 PRESET_ROW_LIMIT 截断。未配置 = 恒等
        // 元，字节级零行为变化。（overlay 由调用方解析后传入——runStrategy /
        // composite 子策略循环各解析一次，快照自述共用同一实例。M140：扩展列
        // 条件经 extSnapshot 按标的绑定截面值源；无引用时快照为空、逐位同旧。）
        if (strategy instanceof CrossSectionalStrategy crossSectional) {
            List<StrategySignal> signals = crossSectional.evaluateCrossSection(aligned, params);
            for (int i = 0; i < aligned.size(); i++) {
                appendHit(rows, aligned.get(i),
                        overlay.andEntry(aligned.get(i), signals.get(i),
                                extValuesFor(extSnapshot, aligned.get(i).symbol())));
            }
        } else {
            for (StrategyWindow window : aligned) {
                appendHit(rows, window,
                        overlay.andEntry(window, strategy.evaluate(window, params),
                                extValuesFor(extSnapshot, window.symbol())));
            }
        }
        applyMetaScoring(strategy, rows, aligned, overrides);
        boolean allScored = rows.stream().allMatch(r -> r.get("score") != null);
        if (!rows.isEmpty() && allScored) {
            rows.sort(Comparator.comparingDouble(
                    (Map<String, Object> r) -> ((Number) r.get("score")).doubleValue()).reversed());
        }
        if (rows.size() > PRESET_ROW_LIMIT) {
            rows = new ArrayList<>(rows.subList(0, PRESET_ROW_LIMIT));
        }
        return rows;
    }

    /**
     * META 评分接线（checkpoint §二十九；上游 build_matrix_score 运行面）：
     * 有效评分（{@link StrategyMetaCatalog} 种子 + 用户覆盖档合并/替换）非空时，
     * 先为受控虚拟评分域补窗口计算值（行只带当日 bar 列），再截面打分逐行覆写
     * {@code "score"} 键（含 fail-closed 零分行——上游 score[~all_finite]=0），
     * 排序沿用调用方「全带评分按分降序」块。评分未配置（缺档/Σw≤0）→ 不动行，
     * 保留策略自带分（上游 fallback 分支 3 同语义）。
     */
    private void applyMetaScoring(BuiltinStrategy strategy, List<Map<String, Object>> rows,
                                  List<StrategyWindow> aligned,
                                  Map<String, Object> overrides) {
        if (rows.isEmpty()) {
            return;
        }
        var meta = StrategyMetaCatalog.metaFor(strategy.id());
        Map<String, Double> defaults = meta == null ? Map.of() : meta.scoring();
        Map<String, Double> scoring = StrategyScorer.effectiveScoring(defaults, overrides);
        if (scoring.isEmpty()) {
            return;
        }
        Map<String, String> directions = StrategyScorer.scoringDirections(overrides);
        Map<String, StrategyWindow> windowBySymbol = new LinkedHashMap<>();
        for (StrategyWindow window : aligned) {
            windowBySymbol.put(window.symbol(), window);
        }
        for (Map<String, Object> row : rows) {
            StrategyWindow window = windowBySymbol.get(String.valueOf(row.get("symbol")));
            for (String field : scoring.keySet()) {
                if (row.containsKey(field) || window == null) {
                    continue;
                }
                Double virtual = StrategyScorer.virtualValue(field, window);
                if (virtual != null) {
                    row.put(field, virtual);
                }
            }
        }
        double[] scores = StrategyScorer.scoreRows(rows, scoring, directions);
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).put("score", scores[i]);
        }
    }

    private static void appendHit(List<Map<String, Object>> rows, StrategyWindow window,
                                  StrategySignal signal) {
        if (window.isEmpty() || !signal.hit()) {
            return;
        }
        Map<String, Object> row = ScreenerRows.row(window.symbol(), window.latest());
        if (signal.score() != null) {
            row.put("score", signal.score());
        }
        rows.add(row);
    }

    // ------------------------------------------------------------- 辅助

    private void persist(String strategyKey, Map<String, Object> params, ScreenerRunResult result,
                         long userId) {
        try {
            LocalDate asOf = LocalDate.parse(result.asOf());
            runRepository.insert(userId, strategyKey,
                    JSON.writeValueAsString(params), asOf,
                    result.total(), JSON.writeValueAsString(shape(result)));
            // 追加保留上限（票07 评审）：同 (user, strategy, as_of) 只留最近 20 条
            runRepository.trimKeepingLatest(userId, strategyKey, asOf,
                    ScreenerRunRepository.RETENTION_PER_DAY);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("screener snapshot serialize failed", e);
        }
        queryExe.evictCache(userId);
    }

    /** 候选窗口装配（symbol 升序；评估日对齐由前缀截断保证）。 */
    private Map<String, List<StrategyBar>> windowsFor(
            ScreenerStage1Exe.Stage1Result stage1, String assetType) {
        return marketView.loadWindows(stage1.candidates().stream()
                .map(ScreenerStage1Exe.Candidate::symbol).toList(), stage1.asOf(), assetType);
    }

    /**
     * 批量路径窗口装配入口（run_all 层对同一候选集只装配一次，结果经
     * {@link #runPreset(BuiltinStrategy, ScreenerStage1Exe.Stage1Result, Map, long)}
     * 传入各策略——逐策略重复读 120 个分区是纯浪费，且会把评估自身逼进超时防护）。
     */
    Map<String, List<StrategyBar>> windowsForBatch(
            ScreenerStage1Exe.Stage1Result stage1, String assetType) {
        return windowsFor(stage1, assetType);
    }

    /** ScreenerResult 契约形状（docs/api-contract §2.5；data_not_ready 为票08
     * 降级标注的超集键，仅在非空时输出）。 */
    public static Map<String, Object> shape(ScreenerRunResult result) {
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("as_of", result.asOf());
        shape.put("strategy", result.strategy());
        shape.put("rows", result.rows());
        shape.put("total", result.total());
        shape.put("elapsed_ms", result.elapsedMs());
        if (!result.dataNotReady().isEmpty()) {
            shape.put("data_not_ready", result.dataNotReady());
        }
        return shape;
    }

    private static StrategyParams defaultParams(BuiltinStrategy strategy) {
        try {
            return StrategyParams.defaults(strategy.paramsSchema());
        } catch (IllegalArgumentException e) {
            // 受控策略（如 factor_rank_research 的必填 scoring 映射）默认参数不可装配：
            // fail-closed 报给调用方，不静默降级
            throw new BizException("SCREENER-002",
                    "strategy requires explicit params: " + strategy.id());
        }
    }

    /**
     * 默认参数 + 用户覆盖合并（checkpoint §二十七，上游 run_preset
     * {@code params = dict(overrides.get("params"))} 同语义）：无覆盖 → 默认；
     * 有覆盖 → {@code StrategyParams.of(schema, override)}（schema 校验齐全——
     * 未知参数/越界值 fail-closed 400；缺省键由 of 按 schema 补默认）。组合
     * params（merge_mode/min_confirm）同一路径（key=combo.id）。
     */
    private StrategyParams mergedParams(String strategyId, List<StrategyParam> schema,
                                        long userId) {
        Map<String, Object> overrides = configExe.load(userId, strategyId);
        if (overrides.get("params") instanceof Map<?, ?> raw && !raw.isEmpty()) {
            Map<String, Object> params = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : raw.entrySet()) {
                params.put(String.valueOf(e.getKey()), e.getValue());
            }
            try {
                return StrategyParams.of(schema, params);
            } catch (IllegalArgumentException e) {
                throw new BizException("SCREENER-002",
                        "strategy override params invalid: " + strategyId + ": " + e.getMessage());
            }
        }
        try {
            return StrategyParams.defaults(schema);
        } catch (IllegalArgumentException e) {
            throw new BizException("SCREENER-002",
                    "strategy requires explicit params: " + strategyId);
        }
    }

    private static List<ScreenerFields.Condition> parseConditions(List<String> conditions) {
        if (conditions == null || conditions.isEmpty()) {
            return List.of();   // 无条件 → 0 行（TSP 同语义，runConditions 已前置处理）
        }
        try {
            return conditions.stream().map(ScreenerFields.Condition::parse).toList();
        } catch (IllegalArgumentException e) {
            throw new BizException("SCREENER-003", "invalid condition: " + e.getMessage());
        }
    }

    /**
     * order_by 解析：{@code field} | {@code field:desc} | {@code field:asc} |
     * {@code -field}（desc）。null 值恒排尾（NaN≡null 不参与比较、不补零）。
     */
    private static Comparator<Map<String, Object>> parseOrderBy(String orderBy) {
        if (orderBy == null || orderBy.isBlank()) {
            return null;   // 保持 symbol 升序（评估序）
        }
        String text = orderBy.trim().toLowerCase(Locale.ROOT);
        boolean desc = text.startsWith("-") || text.endsWith(":desc");
        String column = text;
        if (column.startsWith("-")) {
            column = column.substring(1);
        }
        if (column.endsWith(":desc")) {
            column = column.substring(0, column.length() - ":desc".length());
        } else if (column.endsWith(":asc")) {
            column = column.substring(0, column.length() - ":asc".length());
        }
        column = column.trim();
        // M140：ext_ 扩展列形状放行（存在性由 resolve 反查裁决——未知列
        // SCREENER-008 loud，比 parse 处一票拒更精准可报）
        if (!ScreenerFields.supported(column) && !ExtColumns.isExtColumn(column)) {
            throw new BizException("SCREENER-004", "unsupported order_by column: " + orderBy);
        }
        final String resolved = column;
        return (a, b) -> compareNullable(a.get(resolved), b.get(resolved), desc);
    }

    private static int compareNullable(Object left, Object right, boolean desc) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return 1;    // null 恒排尾（与方向无关）
        }
        if (right == null) {
            return -1;
        }
        int c = Double.compare(((Number) left).doubleValue(), ((Number) right).doubleValue());
        return desc ? -c : c;
    }

    private static String iso(LocalDate date) {
        return date == null ? null : date.toString();
    }

    private static long elapsedMs(long nanoStart) {
        return (System.nanoTime() - nanoStart) / 1_000_000L;
    }
}
