package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.app.screener.ScreenerFields;
import com.cosine.stock.app.screener.ScreenerMarketQryExe;
import com.cosine.stock.app.screener.ScreenerQueryExe;
import com.cosine.stock.app.screener.ScreenerRunAllExe;
import com.cosine.stock.app.screener.ScreenerRunExe;
import com.cosine.stock.app.screener.ScreenerRunExe.ScreenerRunResult;
import com.cosine.stock.app.screener.ScreenerStage1Exe;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyMetaCatalog;
import com.cosine.stock.domain.strategy.StrategyRegistry;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * TSP 兼容 Screener 端点族（票 M2-07，ADR-0006 原生 JSON、无 COLA 包装）。
 * 路径/参数保持 TSP 蛇形；响应形状见 docs/api-contract §2.5（九端点逐一 S1）：
 * GET  /api/screener/strategies（策略目录，TSP presets 兼容形状）
 * POST /api/screener/run          体 {conditions, order_by?, limit, pool?, ext_columns, asset_type}
 * POST /api/screener/run_preset   体 {strategy_id, pool?, as_of, ext_columns, asset_type, timeframe}
 * GET  /api/screener/cached?ext_columns?
 * GET  /api/screener/cached-summary
 * GET  /api/screener/cached-result/{strategyId}?ext_columns?
 * GET  /api/screener/market-snapshot?as_of?
 * POST /api/screener/run_all      体 {as_of, strategy_ids?, asset_type, timeframe, summary_only}
 * GET  /api/screener/limit-ladder?as_of?&ext_columns?&direction?
 *
 * <p>ext_columns（逗号分隔）为 TSP 扩展列通道的兼容参数：M2 数据面无独立扩展
 * parquet，命中/快照行本身已透出 enriched + 双族指标<b>全列</b>（ScreenerRows），
 * 支持列的请求天然满足、未知列忽略（不 500）；limit-ladder 上则显式把请求列
 * 附加到层内 stock 行。运行/缓存全部按当前登录用户隔离（app 层取上下文）。
 */
@RestController
@RequestMapping("/api/screener")
public class ScreenerTspController {

    private final ScreenerRunExe runExe;
    private final ScreenerRunAllExe runAllExe;
    private final ScreenerQueryExe queryExe;
    private final ScreenerMarketQryExe marketQryExe;
    private final StrategyRegistry registry;
    private final CompositeStrategyStore compositeStore;

    public ScreenerTspController(ScreenerRunExe runExe,
                                 ScreenerRunAllExe runAllExe,
                                 ScreenerQueryExe queryExe,
                                 ScreenerMarketQryExe marketQryExe,
                                 StrategyRegistry registry,
                                 CompositeStrategyStore compositeStore) {
        this.runExe = runExe;
        this.runAllExe = runAllExe;
        this.queryExe = queryExe;
        this.marketQryExe = marketQryExe;
        this.registry = registry;
        this.compositeStore = compositeStore;
    }

    // --------------------------------------------------------------- 目录

    /**
     * 策略目录（TSP /api/screener/strategies 兼容形状 {presets, load_errors}；
     * 条目为 api-contract §2.6 StrategyDetail 中票07 可用的字段子集——tags/scoring
     * 等 Java 侧 META 未接线的元数据给合理默认值）。TSP 同语义：<b>research_only
     * 策略不入目录</b>（截面研究策略，无默认参数不可直接运行）。composite 组合
     * （守护冠军组合等）按上游引擎「all 含 composite」语义追加在 builtin 之后。
     */
    @GetMapping("/strategies")
    public Map<String, Object> strategies() {
        List<Map<String, Object>> presets = new ArrayList<>();
        for (BuiltinStrategy strategy : registry.all()) {
            if (strategy instanceof CrossSectionalStrategy) {
                continue;   // TSP 同语义：research_only 不入目录
            }
            presets.add(presetEntry(strategy));
        }
        for (CompositeStrategy combo : compositeStore.list()) {
            presets.add(compositeEntry(combo));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("presets", presets);
        body.put("load_errors", List.of());
        return body;
    }

    /**
     * 策略目录条目（票07 共享构造：{@link StrategyTspController} 的
     * §2.6 StrategyDetail 形状在本条目之上增量补键，故包内可见）。
     */
    static Map<String, Object> presetEntry(BuiltinStrategy strategy) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", strategy.id());
        entry.put("name", strategy.name());
        entry.put("description", strategy.description());
        entry.put("tags", List.of());                       // META tags 未接线（默认空）
        entry.put("source", "builtin");
        entry.put("execution_backend", "matrix_native");
        entry.put("asset_types", List.of("stock"));
        entry.put("timeframes", List.of("1d"));
        entry.put("version", "1.0.0");
        // TSP 引擎 DEFAULT_BASIC_FILTER 共同核心（初筛 Stage-1 同源语义）
        Map<String, Object> basicFilter = new LinkedHashMap<>();
        basicFilter.put("price_min", ScreenerFields.PRICE_MIN);
        basicFilter.put("price_max", ScreenerFields.PRICE_MAX);
        basicFilter.put("amount_min", ScreenerFields.AMOUNT_MIN);
        basicFilter.put("exclude_st", true);
        basicFilter.put("exclude_halted", true);
        entry.put("basic_filter", basicFilter);
        List<Map<String, Object>> params = new ArrayList<>();
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (StrategyParam p : strategy.paramsSchema()) {
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("id", p.id());
            def.put("label", p.label());
            def.put("type", p.type().name().toLowerCase(Locale.ROOT));
            def.put("default", p.required() ? null : p.defaultValue());
            if (p.min() != null) {
                def.put("min", p.min());
            }
            if (p.max() != null) {
                def.put("max", p.max());
            }
            if (p.step() != null) {
                def.put("step", p.step());
            }
            params.add(def);
            if (!p.required()) {
                defaults.put(p.id(), p.defaultValue());
            }
        }
        entry.put("params", params);
        entry.put("params_defaults", defaults);
        entry.put("research_only", strategy instanceof CrossSectionalStrategy);
        entry.put("order_by", "score");
        entry.put("descending", true);
        entry.put("limit", ScreenerRunExe.PRESET_ROW_LIMIT);
        // META 展示面接线（checkpoint §二十八，上游 seeds 逐文件对偶）：
        // tags/scoring/limit + entry/exit 信号 + 风控——缺档保持契约默认
        StrategyMetaCatalog.Meta meta = StrategyMetaCatalog.metaFor(strategy.id());
        if (meta != null) {
            entry.put("tags", meta.tags());
            entry.put("scoring", meta.scoring());
            entry.put("limit", meta.displayLimit());
            entry.put("stop_loss", meta.stopLoss());
            entry.put("max_hold_days", meta.maxHoldDays());
        } else {
            entry.put("scoring", Map.of());
        }
        return entry;
    }

    /** composite 组合目录条目（presetEntry 形状同构；source/backend 标 composite）。 */
    static Map<String, Object> compositeEntry(CompositeStrategy combo) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", combo.id());
        entry.put("name", combo.name());
        entry.put("description", combo.description());
        entry.put("tags", List.of());
        entry.put("source", "composite");
        entry.put("execution_backend", "composite");
        entry.put("asset_types", List.of("stock"));
        entry.put("timeframes", List.of("1d"));
        entry.put("version", "1.0.0");
        Map<String, Object> basicFilter = new LinkedHashMap<>();
        basicFilter.put("price_min", ScreenerFields.PRICE_MIN);
        basicFilter.put("price_max", ScreenerFields.PRICE_MAX);
        basicFilter.put("amount_min", ScreenerFields.AMOUNT_MIN);
        basicFilter.put("exclude_st", true);
        basicFilter.put("exclude_halted", true);
        entry.put("basic_filter", basicFilter);
        List<Map<String, Object>> params = new ArrayList<>();
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (StrategyParam p : combo.paramsSchema()) {
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("id", p.id());
            def.put("label", p.label());
            def.put("type", p.type().name().toLowerCase(Locale.ROOT));
            def.put("default", p.required() ? null : p.defaultValue());
            if (p.min() != null) {
                def.put("min", p.min());
            }
            if (p.max() != null) {
                def.put("max", p.max());
            }
            if (p.step() != null) {
                def.put("step", p.step());
            }
            params.add(def);
            if (!p.required()) {
                defaults.put(p.id(), p.defaultValue());
            }
        }
        entry.put("params", params);
        entry.put("params_defaults", defaults);
        entry.put("scoring", Map.of());
        entry.put("research_only", false);
        entry.put("order_by", "score");
        entry.put("descending", true);
        entry.put("limit", ScreenerRunExe.PRESET_ROW_LIMIT);
        entry.put("children", combo.children().stream()
                .map(child -> Map.of("strategy_id", child.strategyId(),
                        "weight", child.weight()))
                .toList());
        return entry;
    }

    // --------------------------------------------------------------- 运行

    /** POST /run：自定义条件选股（最小 DSL 范围见 ScreenerRunExe javadoc）。 */
    @PostMapping("/run")
    public Map<String, Object> run(@RequestBody RunCmd cmd) {
        validateAssetType(cmd.asset_type());
        return ScreenerRunExe.shape(runExe.runConditions(
                cmd.conditions(), cmd.order_by(), cmd.limit(), cmd.pool(), cmd.as_of()));
    }

    /** POST /run_preset：注册策略运行（默认参数）。 */
    @PostMapping("/run_preset")
    public Map<String, Object> runPreset(@RequestBody PresetCmd cmd) {
        validateTimeframe(cmd.timeframe());
        validateAssetType(cmd.asset_type());
        return ScreenerRunExe.shape(runExe.runPreset(
                cmd.strategy_id(), cmd.pool(), cmd.as_of()));
    }

    /**
     * POST /run_all：批量执行（串行 + 单策略超时防护）。summary_only=false 返回
     * 完整 ScreenerResult 形（TSP 该模式 {total, as_of, rows} 的超集，多
     * strategy/elapsed_ms 两键，前端按需取用）。
     */
    @PostMapping("/run_all")
    public Map<String, Object> runAll(@RequestBody RunAllCmd cmd) {
        validateTimeframe(cmd.timeframe());
        validateAssetType(cmd.asset_type());
        boolean summaryOnly = cmd.summary_only() == null || cmd.summary_only();
        ScreenerRunAllExe.RunAllOutcome outcome =
                runAllExe.runAll(cmd.as_of(), cmd.strategy_ids(), !summaryOnly);
        Map<String, Object> results = new LinkedHashMap<>();
        for (Map.Entry<String, ScreenerRunResult> e : outcome.results().entrySet()) {
            if (summaryOnly) {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("total", e.getValue().total());
                summary.put("as_of", e.getValue().asOf());
                results.put(e.getKey(), summary);
            } else {
                results.put(e.getKey(), ScreenerRunExe.shape(e.getValue()));
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as_of", outcome.asOf());
        body.put("results", results);
        return body;
    }

    // --------------------------------------------------------------- 缓存

    /** GET /cached：全策略 rows 全量（ext_columns 兼容参数，见类注释）。 */
    @GetMapping("/cached")
    public Map<String, Object> cached(@RequestParam(required = false) String ext_columns) {
        parseExtColumns(ext_columns);   // 形式校验（支持列已全量在行内）
        return queryExe.cachedAll();
    }

    /** GET /cached-summary。 */
    @GetMapping("/cached-summary")
    public Map<String, Object> cachedSummary() {
        return queryExe.cachedSummary();
    }

    /** GET /cached-result/{strategyId}。 */
    @GetMapping("/cached-result/{strategyId}")
    public Map<String, Object> cachedResult(@PathVariable String strategyId,
                                            @RequestParam(required = false) String ext_columns) {
        parseExtColumns(ext_columns);
        return queryExe.cachedResult(strategyId);
    }

    // --------------------------------------------------------------- 总览

    /** GET /market-snapshot：enriched 最新交易日（或 as_of）全标的一行一档。 */
    @GetMapping("/market-snapshot")
    public Map<String, Object> marketSnapshot(@RequestParam(required = false) LocalDate as_of) {
        return marketQryExe.snapshot(as_of);
    }

    /** GET /limit-ladder：连板梯队（direction=down 为连跌）。 */
    @GetMapping("/limit-ladder")
    public Map<String, Object> limitLadder(@RequestParam(required = false) LocalDate as_of,
                                           @RequestParam(required = false) String ext_columns,
                                           @RequestParam(required = false) String direction) {
        return marketQryExe.limitLadder(as_of, direction, parseExtColumns(ext_columns));
    }

    // --------------------------------------------------------------- 辅助

    /** ext_columns：逗号分隔列名（仅形式校验；行已全列透出，未知列不报错）。 */
    private static List<String> parseExtColumns(String extColumns) {
        if (extColumns == null || extColumns.isBlank()) {
            return List.of();
        }
        return Arrays.stream(extColumns.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static void validateTimeframe(String timeframe) {
        if (timeframe != null && !"1d".equals(timeframe)) {
            // 引擎仅日线（1m 属 minute_filter 通道，M2 未接线）——fail-closed
            throw new BizException("SCREENER-006",
                    "unsupported timeframe (daily engine only): " + timeframe);
        }
    }

    private static void validateAssetType(String assetType) {
        if (assetType != null && !"stock".equals(assetType)) {
            // etf 数据面（独立标的目录/行情源）M2 未接线——fail-closed 而非静默返回股票数据
            throw new BizException("SCREENER-007",
                    "asset_type must be 'stock' (etf data plane not wired): " + assetType);
        }
    }

    /** POST /run 请求体（api-contract §2.5；as_of 为 TSP CustomRequest 的兼容超集）。 */
    public record RunCmd(List<String> conditions, String order_by, Integer limit,
                         List<String> pool, LocalDate as_of, String ext_columns,
                         String asset_type) {
    }

    /** POST /run_preset 请求体。 */
    public record PresetCmd(String strategy_id, List<String> pool, LocalDate as_of,
                            String ext_columns, String asset_type, String timeframe) {
    }

    /** POST /run_all 请求体（summary_only 缺省 true）。 */
    public record RunAllCmd(LocalDate as_of, List<String> strategy_ids, String asset_type,
                            String timeframe, Boolean summary_only) {
    }
}
