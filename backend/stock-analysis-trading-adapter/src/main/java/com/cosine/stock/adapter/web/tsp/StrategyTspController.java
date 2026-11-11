package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.StrategyPoolExe;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * TSP 兼容策略引擎目录端点族（票 M2-09 点亮补缺，ADR-0006 原生 JSON）。
 * Screener 页的策略列表消费的是 §2.6 的 {@code GET /api/strategies}
 * （前端 {@code api.screenerStrategies} 读 {@code data.strategies} 映射为
 * presets），并非票07 的 {@code GET /api/screener/strategies}——本控制器按
 * StrategyDetail 形状补齐该缺口。路径/参数保持 TSP 蛇形。
 *
 * <p>条目构造复用 {@link ScreenerTspController#presetEntry}（票07 目录条目），
 * 在其上增量补齐 StrategyDetail 契约键（scoring_directions / entry_signals /
 * exit_signals / stop_loss 等 Java 侧 META 未接线的元数据给契约允许的默认值）。
 * research_only 不入目录（TSP 同语义，票07 已定）。
 *
 * <p><b>写路径的有意收窄（偏差文档 A5）</b>：config 保存/重置端点校验策略
 * 存在后回 {@code {ok:true}}，但<b>不持久化、不影响运行</b>（M2 运行链为
 * 默认参数，per-user 参数覆盖属后续票）；策略为编译期内置（StrategyRegistry），
 * reload 为 no-op 计数、builtin 删除 fail-closed 400、source 返回合成说明
 * （无 Python 源文件）。AI 建策略族（build/code-save/ai）M2 不实现。
 */
@RestController
public class StrategyTspController {

    private final StrategyRegistry registry;
    private final StrategyPoolExe strategyPool;

    public StrategyTspController(StrategyRegistry registry, StrategyPoolExe strategyPool) {
        this.registry = registry;
        this.strategyPool = strategyPool;
    }

    /**
     * GET /api/strategies（§2.6）：{strategies: StrategyDetail[], load_errors}。
     * Query: asset_type?（stock/etf/index，不传不过滤）、timeframe?（1d/1m，
     * 不传不过滤；前端 timeframe='all' 时不传参）。
     */
    @GetMapping("/api/strategies")
    public Map<String, Object> list(@RequestParam(required = false) String asset_type,
                                    @RequestParam(required = false) String timeframe) {
        // 策略库元数据（TSP v0.3.35 回移）：meta 无记录的策略 → null（前端
        // selectableStrategies 按 archived 过滤、added_at 排序消费）
        Map<String, Object> library = strategyPool.libraryMetadata();
        List<Map<String, Object>> strategies = new ArrayList<>();
        for (BuiltinStrategy strategy : registry.all()) {
            if (strategy instanceof CrossSectionalStrategy) {
                continue;   // TSP 同语义：research_only 不入目录
            }
            Map<String, Object> entry = detail(strategy);
            if (!matches(entry, "asset_types", asset_type)
                    || !matches(entry, "timeframes", timeframe)) {
                continue;
            }
            entry.put("library", library.get(strategy.id()));
            strategies.add(entry);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("strategies", strategies);
        body.put("load_errors", List.of());
        return body;
    }

    /** GET /api/strategies/{id}：单策略 StrategyDetail（未知/research_only id fail-closed 400）。 */
    @GetMapping("/api/strategies/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        Map<String, Object> entry = detail(findCatalog(id));
        entry.put("library", strategyPool.libraryMetadata().get(id));
        return entry;
    }

    /**
     * GET /api/strategies/{id}/source：{code, source}。M2 策略为编译期内置
     * Java 类，无 Python 源文件——code 为合成说明（前端仅 AI 修改路径展示）。
     */
    @GetMapping("/api/strategies/{id}/source")
    public Map<String, Object> source(@PathVariable String id) {
        BuiltinStrategy strategy = findCatalog(id);
        String code = "// Java matrix_native builtin strategy (compiled into the backend,\n"
                + "// no Python source file). id=" + strategy.id()
                + ", params=" + strategy.paramsSchema().size() + "\n";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("source", "builtin");
        return body;
    }

    /**
     * POST /api/strategies/reload：{ok:true, count}。策略为编译期内置，
     * 重载语义 = 注册表计数回显（no-op）；目录本身无文件系统来源可重载。
     */
    @PostMapping("/api/strategies/reload")
    public Map<String, Object> reload() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("count", registry.size());
        return body;
    }

    /** POST /api/strategies/config：参数覆盖保存——校验后回 {ok:true}（不持久化，见类注释）。 */
    @PostMapping("/api/strategies/config")
    public Map<String, Object> saveConfig(@RequestBody ConfigCmd cmd) {
        findCatalog(cmd == null ? null : cmd.strategy_id());
        return ok();
    }

    /** PATCH /api/strategies/config：TSP 同形别名（语义同 POST）。 */
    @PatchMapping("/api/strategies/config")
    public Map<String, Object> patchConfig(@RequestBody ConfigCmd cmd) {
        return saveConfig(cmd);
    }

    /** DELETE /api/strategies/config/{strategyId}：覆盖重置——校验后回 {ok:true}（同上）。 */
    @DeleteMapping("/api/strategies/config/{strategyId}")
    public Map<String, Object> resetConfig(@PathVariable String strategyId) {
        findCatalog(strategyId);
        return ok();
    }

    /** DELETE /api/strategies/{id}：内置策略不可删除（fail-closed 400，TSP 同语义）。 */
    @DeleteMapping("/api/strategies/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        find(id);
        throw new BizException("STRATEGY-002",
                "builtin strategy cannot be deleted: " + id);
    }

    // --------------------------------------------------------------- 辅助

    private BuiltinStrategy find(String id) {
        if (id == null || id.isBlank()) {
            throw new BizException("STRATEGY-001", "strategy id is required");
        }
        return registry.find(id)
                .orElseThrow(() -> new BizException("STRATEGY-001", "unknown strategy id: " + id));
    }

    /**
     * 目录可达性校验（detail/source/config 共用）：未知 id、空 id、research_only
     * （不入目录——目录外策略无运行/配置面，TSP 同语义）均 fail-closed 400。
     */
    private BuiltinStrategy findCatalog(String id) {
        BuiltinStrategy strategy = find(id);
        if (strategy instanceof CrossSectionalStrategy) {
            throw new BizException("STRATEGY-001",
                    "research_only strategy is not addressable: " + id);
        }
        return strategy;
    }

    private static Map<String, Object> ok() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        return body;
    }

    /**
     * StrategyDetail 完整形状 = 票07 目录条目 + §2.6 其余键的默认值
     * （scoring_directions/entry/exit/风控/持仓元数据 Java 侧 META 未接线）。
     */
    private static Map<String, Object> detail(BuiltinStrategy strategy) {
        Map<String, Object> entry = ScreenerTspController.presetEntry(strategy);
        entry.put("scoring_directions", new LinkedHashMap<String, Object>());
        entry.put("entry_signals", List.of());
        entry.put("exit_signals", List.of());
        entry.put("minute_exit_trigger_supported_signals", List.of());
        entry.put("stop_loss", null);
        entry.put("take_profit", null);
        entry.put("trailing_stop", null);
        entry.put("trailing_take_profit_activate", null);
        entry.put("trailing_take_profit_drawdown", null);
        entry.put("max_hold_days", null);
        entry.put("display_limit", null);
        entry.put("composite_children", null);
        return entry;
    }

    /** asset_type/timeframe 过滤：条目声明列表含该值即通过（null = 不过滤）。 */
    private static boolean matches(Map<String, Object> entry, String key, String value) {
        if (value == null || value.isBlank()) {
            return true;
        }
        Object list = entry.get(key);
        return list instanceof List<?> types
                && types.contains(value.toLowerCase(Locale.ROOT));
    }

    /** POST/PATCH /api/strategies/config 请求体（§2.6）。 */
    public record ConfigCmd(String strategy_id, Map<String, Object> overrides) {
    }

    /** 策略代码构建面（上游 Python 运行时 DSL→策略代码），本部署未接入——点击时如实 400。 */
    private Map<String, Object> buildUnavailable() {
        throw new com.alibaba.cola.exception.BizException("STRATEGY-BUILD-001",
                "策略代码构建面未接入本部署（依赖上游 Python 运行时）");
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/strategies/code/validate")
    public Map<String, Object> validateCode() {
        return buildUnavailable();
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/strategies/code/save")
    public Map<String, Object> saveCode() {
        return buildUnavailable();
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/strategies/ai/save")
    public Map<String, Object> aiSave() {
        return buildUnavailable();
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/strategies/composite/save")
    public Map<String, Object> compositeSave() {
        return buildUnavailable();
    }
}
