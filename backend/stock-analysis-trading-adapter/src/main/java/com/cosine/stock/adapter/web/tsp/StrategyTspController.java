package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.app.screener.ScreenerRunAllExe;
import com.cosine.stock.app.screener.ScreenerRunExe;
import com.cosine.stock.app.screener.StrategyPoolExe;
import com.cosine.stock.app.strategy.SignalGenerateExe;
import com.cosine.stock.app.strategy.StrategyAiIterateExe;
import com.cosine.stock.domain.signal.EntryOverlay;
import com.cosine.stock.app.strategy.StrategyConfigExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyMetaCatalog;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.time.LocalDate;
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
 * 在其上增量补齐 StrategyDetail 契约键（META 展示面真值经 StrategyMetaCatalog
 * 投影——checkpoint §二十八；scoring_directions 契约默认空）。
 * research_only 不入目录（TSP 同语义，票07 已定）。
 *
 * <p><b>写路径终态（偏差文档 A5，checkpoint §二十七撤 shim）</b>：config
 * 保存/重置端点 per-user 覆盖档真持久化（{@link StrategyConfigExe}），detail/
 * 目录投影 merge 覆盖值，运行链 params merge 生效（scoring 等族落盘不消费
 * ——诚实边界见偏差文档 A5 终态行）；组合档删除（§二十四）；策略为编译期
 * 内置（StrategyRegistry），reload 为 no-op 计数、builtin 删除 fail-closed
 * 400、source 返回合成说明（无 Python 源文件）。
 */
@RestController
public class StrategyTspController {

    private final StrategyRegistry registry;
    private final StrategyPoolExe strategyPool;
    private final ScreenerRunExe runExe;
    private final ScreenerRunAllExe runAllExe;
    private final SignalGenerateExe signalGenerate;
    private final StrategyAiIterateExe iterateExe;
    private final CompositeStrategyStore compositeStore;
    private final StrategyConfigExe configExe;
    private final UserContextResolver users;

    public StrategyTspController(StrategyRegistry registry, StrategyPoolExe strategyPool,
                                 ScreenerRunExe runExe,
                                 ScreenerRunAllExe runAllExe,
                                 SignalGenerateExe signalGenerate,
                                 StrategyAiIterateExe iterateExe,
                                 CompositeStrategyStore compositeStore,
                                 StrategyConfigExe configExe,
                                 UserContextResolver users) {
        this.registry = registry;
        this.strategyPool = strategyPool;
        this.runExe = runExe;
        this.runAllExe = runAllExe;
        this.signalGenerate = signalGenerate;
        this.iterateExe = iterateExe;
        this.compositeStore = compositeStore;
        this.configExe = configExe;
        this.users = users;
    }

    /**
     * GET /api/strategies（§2.6）：{strategies: StrategyDetail[], load_errors}。
     * Query: asset_type?（stock/etf/index，不传不过滤）、timeframe?（1d/1m，
     * 不传不过滤；前端 timeframe='all' 时不传参）。条目经当前用户覆盖配置
     * merge（checkpoint §二十七：name/description 覆盖生效——上游 presets
     * 目录同源语义）。
     */
    @GetMapping("/api/strategies")
    public Map<String, Object> list(@RequestParam(required = false) String asset_type,
                                    @RequestParam(required = false) String timeframe) {
        // 策略库元数据（TSP v0.3.35 回移）：meta 无记录的策略 → null（前端
        // selectableStrategies 按 archived 过滤、added_at 排序消费）
        Map<String, Object> library = strategyPool.libraryMetadata();
        Map<String, Map<String, Object>> overrides =
                configExe.loadAll(users.currentUserId());
        List<Map<String, Object>> strategies = new ArrayList<>();
        for (BuiltinStrategy strategy : registry.all()) {
            if (strategy instanceof CrossSectionalStrategy) {
                continue;   // TSP 同语义：research_only 不入目录
            }
            Map<String, Object> entry = detail(strategy,
                    overrides.get(strategy.id()));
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

    /**
     * GET /api/strategies/{id}：单策略 StrategyDetail（未知/research_only id
     * fail-closed 400）。经当前用户覆盖 merge（checkpoint §二十七）——
     * Settings 对话框的回读路径：params_defaults 已并用户覆盖值、name/
     * description/basic_filter 为覆盖后有效值（上游 _strategy_detail 同构）。
     */
    @GetMapping("/api/strategies/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        Map<String, Object> entry = detail(findCatalog(id),
                configExe.load(users.currentUserId(), id));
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

    /**
     * POST /api/strategies/config：参数覆盖保存（checkpoint §二十七真做，撤
     * M2 A5 shim）：校验策略/组合存在后<b>全量覆盖写</b>当前用户档（上游
     * save_config 同语义——vendored Settings 对话框提交全形状载荷）。
     * 可寻址域 = builtin 策略 + 组合（Settings 对话框 composite 分支的
     * children 权重同样经此保存）。
     * M138：overlay_filter 保存门（上游 validate_overlay_conditions 移植）——
     * 非法条件 400 STRATEGY-005，运行链只见「合法或未配置」。
     */
    @PostMapping("/api/strategies/config")
    public Map<String, Object> saveConfig(@RequestBody ConfigCmd cmd) {
        findAddressable(cmd == null ? null : cmd.strategy_id());
        validateOverlay(cmd.overrides());
        configExe.save(users.currentUserId(), cmd.strategy_id(), cmd.overrides());
        return ok();
    }

    /**
     * PATCH /api/strategies/config：增量保存——读旧档 merge 提交键后覆盖写
     * （上游 patch_config 同语义；POST 是全量写，PATCH 只动提交键）。
     * M138 同 saveConfig：overlay_filter 保存门。
     */
    @PatchMapping("/api/strategies/config")
    public Map<String, Object> patchConfig(@RequestBody ConfigCmd cmd) {
        findAddressable(cmd == null ? null : cmd.strategy_id());
        validateOverlay(cmd.overrides());
        configExe.patch(users.currentUserId(), cmd.strategy_id(), cmd.overrides());
        return ok();
    }

    /**
     * overlay_filter 保存门（M138，上游 validate_overlay_conditions 移植）：
     * 提交键在档时解析校验，非法 → 400（fail-closed——静默收下等于把「配置
     * 损坏」推迟到运行链才炸）；未配置（键缺席/null/空 List）恒通过。
     */
    private void validateOverlay(Map<String, Object> overrides) {
        if (overrides == null || !overrides.containsKey("overlay_filter")) {
            return;
        }
        try {
            EntryOverlay.of(overrides);
        } catch (IllegalArgumentException e) {
            throw new BizException("STRATEGY-005",
                    "overlay_filter invalid: " + e.getMessage());
        }
    }

    /** DELETE /api/strategies/config/{strategyId}：覆盖重置（幂等——无覆盖档即已默认态）。 */
    @DeleteMapping("/api/strategies/config/{strategyId}")
    public Map<String, Object> resetConfig(@PathVariable String strategyId) {
        findAddressable(strategyId);
        configExe.delete(users.currentUserId(), strategyId);
        return ok();
    }

    /** 可寻址域：builtin 目录策略（research_only 除外）或组合档。 */
    private void findAddressable(String id) {
        if (id == null || id.isBlank()) {
            throw new BizException("STRATEGY-001", "strategy id is required");
        }
        if (compositeStore.find(id).isPresent()) {
            return;
        }
        findCatalog(id);
    }

    /**
     * DELETE /api/strategies/{id}：组合档删除（checkpoint §二十四，撤 §十二
     * 「组合无删除端点」诚实边界——守护 50 上限 fail-closed 提示清理自此有
     * 清理手段）。组合 id → 组合库删除：被其他组合引用 fail-closed 409
     * （上游 find_dependents 同语义；本仓嵌套建组在建面已拒，此项为存量档
     * 防御）；内置策略不可删（fail-closed 400，TSP 同语义）；未知 id 400
     * （STRATEGY-001 既有口径）。
     */
    @DeleteMapping("/api/strategies/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        if (compositeStore.find(id).isPresent()) {
            List<String> dependents = compositeStore.list().stream()
                    .filter(combo -> combo.children().stream()
                            .anyMatch(child -> child.strategyId().equals(id)))
                    .map(CompositeStrategy::id)
                    .toList();
            if (!dependents.isEmpty()) {
                throw new BizException("STRATEGY-409",
                        "该组合被其他组合引用 " + dependents + "，请先解除引用后再删除");
            }
            compositeStore.delete(id);
            return ok();
        }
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
     * （META 元数据经 §二十八目录投影真值；scoring_directions 契约默认空）。
     */
    /**
     * StrategyDetail 投影 + 用户覆盖 merge（checkpoint §二十七，上游
     * _strategy_detail 的本仓接线域同构）：name/description 覆盖生效；
     * basic_filter 逐键覆盖；params[].default 并入覆盖值（前端 Settings
     * 对话框据此回显）。其余覆盖键（scoring/entry_signals/风控/overlay_filter
     * 等）原样落盘但本仓 detail 不投影（运行链也不消费——诚实边界见偏差
     * 文档 A5 终态行）。
     */
    private Map<String, Object> detail(BuiltinStrategy strategy,
                                       Map<String, Object> overrides) {
        Map<String, Object> entry = ScreenerTspController.presetEntry(strategy);
        // META 展示面接线（checkpoint §二十八）：entry/exit 信号 + 风控真值
        // （tags/scoring/limit/max_hold_days/stop_loss 已由 presetEntry 投影）
        StrategyMetaCatalog.Meta meta = StrategyMetaCatalog.metaFor(strategy.id());
        entry.put("entry_signals", meta == null ? List.of() : meta.entrySignals());
        entry.put("exit_signals", meta == null ? List.of() : meta.exitSignals());
        entry.put("minute_exit_trigger_supported_signals", List.of());
        entry.put("scoring_directions", new LinkedHashMap<String, Object>());
        entry.put("take_profit", null);
        entry.put("trailing_stop", null);
        entry.put("trailing_take_profit_activate", null);
        entry.put("trailing_take_profit_drawdown", null);
        entry.put("display_limit", meta == null ? null : meta.displayLimit());
        entry.put("composite_children", null);
        if (overrides == null || overrides.isEmpty()) {
            return entry;
        }
        // name/description 覆盖（空值不覆盖——上游 `x.get(k) or meta[k]` 同口径）
        applyTextOverride(entry, "name", overrides.get("name"));
        applyTextOverride(entry, "description", overrides.get("description"));
        // 数值/对象键非空即投影（display_limit/max_hold_days/风控五键）
        if (overrides.get("display_limit") != null) {
            entry.put("display_limit", overrides.get("display_limit"));
        }
        Object maxHold = overrides.get("max_hold_days");
        if (maxHold != null) {
            entry.put("max_hold_days", maxHold);
        }
        for (String key : new String[]{"stop_loss", "take_profit", "trailing_stop",
                "trailing_take_profit_activate", "trailing_take_profit_drawdown"}) {
            if (overrides.get(key) != null) {
                entry.put(key, overrides.get(key));
            }
        }
        // basic_filter 逐键覆盖（上游 bf.update(overrides["basic_filter"])）
        if (overrides.get("basic_filter") instanceof Map<?, ?> bfOverride && !bfOverride.isEmpty()) {
            Map<String, Object> bf = new LinkedHashMap<>();
            if (entry.get("basic_filter") instanceof Map<?, ?> base) {
                for (Map.Entry<?, ?> e : base.entrySet()) {
                    bf.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
            for (Map.Entry<?, ?> e : bfOverride.entrySet()) {
                bf.put(String.valueOf(e.getKey()), e.getValue());
            }
            entry.put("basic_filter", bf);
        }
        // params[].default 并入覆盖值（前端回显；schema 本身不动）
        if (overrides.get("params") instanceof Map<?, ?> paramsOverride
                && !paramsOverride.isEmpty() && entry.get("params") instanceof List<?> schema) {
            List<Map<String, Object>> merged = new ArrayList<>();
            for (Object item : schema) {
                if (item instanceof Map<?, ?> def) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : def.entrySet()) {
                        row.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    String paramId = String.valueOf(row.get("id"));
                    if (paramsOverride.containsKey(paramId)) {
                        row.put("default", paramsOverride.get(paramId));
                    }
                    merged.add(row);
                }
            }
            entry.put("params", merged);
        }
        return entry;
    }

    /** 文本覆盖：非空才覆盖（上游 `overrides.get(k) or meta[k]` 同口径）。 */
    private static void applyTextOverride(Map<String, Object> entry, String key, Object override) {
        if (override instanceof String text && !text.isBlank()) {
            entry.put(key, text);
        }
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
        throw new BizException("STRATEGY-BUILD-001",
                "策略代码构建面未接入本部署（依赖上游 Python 运行时）");
    }

    @PostMapping("/api/strategies/code/validate")
    public Map<String, Object> validateCode() {
        return buildUnavailable();
    }

    @PostMapping("/api/strategies/code/save")
    public Map<String, Object> saveCode() {
        return buildUnavailable();
    }

    @PostMapping("/api/strategies/ai/save")
    public Map<String, Object> aiSave() {
        return buildUnavailable();
    }

    @PostMapping("/api/strategies/composite/save")
    public Map<String, Object> compositeSave() {
        return buildUnavailable();
    }

    // ── 策略执行别名（上游 api/strategy.py 与 /api/screener/* 同能力两条路径）──

    /**
     * POST /api/strategies/run：按策略 id 执行（上游 {@code strategy_run}）。
     *
     * <p>与 {@code POST /api/screener/run_preset} 是同一件事的两条路径——上游
     * 两处都有，前端 Screener 页与策略页各调一条。这里直接委托同一 Exe，
     * 避免两份实现漂移。
     */
    @PostMapping("/api/strategies/run")
    public Map<String, Object> run(@RequestBody Map<String, Object> body) {
        String strategyId = str(body, "strategy_id");
        if (strategyId.isBlank()) {
            throw new BizException("STRATEGY-002", "strategy_id 必填");
        }
        var result = runExe.runPreset(strategyId, strList(body, "pool"), date(body.get("as_of")));
        return ScreenerRunExe.shape(result);
    }

    /**
     * POST /api/strategies/run-all：全部策略跑一遍，只回摘要（{as_of, results:{id:{total,as_of}}}）。
     *
     * <p>上游此端点固定 summary 口径；明细走 {@code /api/screener/run_all}。
     */
    @PostMapping("/api/strategies/run-all")
    public Map<String, Object> runAll(@RequestBody(required = false) Map<String, Object> body) {
        var outcome = runAllExe.runAll(date(body == null ? null : body.get("as_of")), null, false);
        Map<String, Object> results = new LinkedHashMap<>();
        for (var e : outcome.results().entrySet()) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("total", e.getValue().total());
            summary.put("as_of", e.getValue().asOf());
            results.put(e.getKey(), summary);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", outcome.asOf());
        out.put("results", results);
        return out;
    }

    /**
     * POST /api/strategies/{id}/publish：把 research_only 草稿策略翻转为公开。
     *
     * <p>本仓策略是编译期内置（{@code StrategyRegistry}），没有「草稿 → 发布」状态机
     * ——所有内置策略本来就是公开可选的。research_only 策略（{@code CrossSectionalStrategy}）
     * 的语义是「不进目录」，不是「待发布」。因此对已公开策略如实回 ok（幂等，前端
     * 只是刷新列表）；对 research_only 策略如实拒绝，因为「发布」它需要一条本仓没有的
     * 状态迁移与签名门。
     */
    @PostMapping("/api/strategies/{id}/publish")
    public Map<String, Object> publish(@PathVariable String id) {
        var found = registry.find(id).orElseThrow(() ->
                new BizException("SCREENER-001", "unknown strategy id: " + id));
        if (found instanceof CrossSectionalStrategy) {
            throw new BizException("STRATEGY-501",
                    "research_only 策略发布需要草稿→公开状态机与签名门，本部署未建（策略为编译期内置）");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("strategy_id", id);
        return out;
    }

    /**
     * POST /api/strategies/ai/test：AI 连通性探测（撤 STRATEGY-501；
     * 上游 api/strategy.py {@code ai_test} 直移——小提示词实探，
     * {@code {ok,model,response[:80]}} | {@code {ok:false,error,error_type}}，
     * ok:false 是正常返回不是异常）。
     */
    @PostMapping("/api/strategies/ai/test")
    public Map<String, Object> aiTest() {
        return signalGenerate.probe();
    }

    /**
     * POST /api/strategies/build 与 /build/stream：两步策略构建（撤 STRATEGY-501
     * 的构建半边）。上游产 Python 策略源码走 sidecar 沙箱编译；本仓无 Python
     * 执行面（code/validate、code/save 为部署形态差异永久拒）——产物是<b>声明式
     * 信号定义</b>（{name, conditions}，白名单校验），保存走信号库
     * /api/custom-signals（落盘即编译生效，通过校验的定义必有验证手段）。
     * step1: name/description/direction/rules → 完整定义；
     * step2: current_code + instruction → 修改后的定义。
     * POST /api/strategies/ai/iterate 仍拒：有界「生成→选股验证→诊断回读」
     * 闭环依赖工具调用模型与逐轮管线重建，本部署未建。
     */
    @PostMapping("/api/strategies/build")
    public Map<String, Object> build(
            @RequestBody(required = false) Map<String, Object> body) {
        return signalGenerate.buildDefinition(
                intOf(body, "step", 1),
                strOf(body, "name"), strOf(body, "description"),
                strOf(body, "direction"), strOf(body, "rules"),
                strOf(body, "current_code"), strOf(body, "instruction"),
                null);
    }

    /** POST /api/strategies/build/stream：同 build 的 NDJSON 流（meta → delta* → result|error）。 */
    @PostMapping(value = "/api/strategies/build/stream", produces = "application/x-ndjson")
    public ResponseEntity<ResponseBodyEmitter>
            buildStream(@RequestBody(required = false) Map<String, Object> body) {
        int step = intOf(body, "step", 1);
        String strategyId = strOf(body, "strategy_id");
        ResponseBodyEmitter emitter =
                new ResponseBodyEmitter(0L);
        Thread.ofVirtual().name("strategy-build-").start(() -> {
            synchronized (emitter) {
                try {
                    emitter.send(ndjson(Map.of("type", "meta",
                                    "strategy_id", strategyId, "step", step)),
                            MediaType.APPLICATION_NDJSON);
                } catch (Exception e) {
                    emitter.complete();
                    return;
                }
            }
            try {
                Map<String, Object> result = signalGenerate.buildDefinition(step,
                        strOf(body, "name"), strOf(body, "description"),
                        strOf(body, "direction"), strOf(body, "rules"),
                        strOf(body, "current_code"), strOf(body, "instruction"),
                        chunk -> {
                            synchronized (emitter) {
                                try {
                                    emitter.send(ndjson(Map.of(
                                                    "type", "delta", "content", chunk)),
                                            MediaType.APPLICATION_NDJSON);
                                } catch (Exception ignored) {
                                    // 客户端断开：继续生成但不再推送
                                }
                            }
                        });
                synchronized (emitter) {
                    try {
                        emitter.send(ndjson(result), MediaType.APPLICATION_NDJSON);
                    } catch (Exception ignored) {
                        // 断连
                    }
                }
            } catch (RuntimeException e) {
                synchronized (emitter) {
                    try {
                        emitter.send(ndjson(Map.of("type", "error",
                                        "message", SafeEcho.sanitize(
                                                e.getMessage() == null ? e.toString() : e.getMessage()))),
                                MediaType.APPLICATION_NDJSON);
                    } catch (Exception ignored) {
                        // 断连
                    }
                }
            }
            emitter.complete();
        });
        return ResponseEntity.ok(emitter);
    }

    /**
     * POST /api/strategies/ai/iterate 真做（checkpoint §二十三，撤 STRATEGY-501
     * 迭代半边）：上游 ai_iterator.py 有界闭环的声明式适配——「生成→回测证据→
     * 诊断→修改」，验证步走 csg_ 求值面真回测（§二十一物化），rounds 证据即前端
     * 四列统计表（total_return/max_drawdown/sharpe/win_rate）。产物 ai_{8hex}
     * 草稿落信号库（enabled=false + research_only=true，不自动上线）；
     * {@code execution_backend} 参数位收下不用（声明式面无 Python 后端语义）。
     * code/validate、code/save 拒面不变（C 档：Python 执行面缺席，部署形态差异）。
     */
    @PostMapping("/api/strategies/ai/iterate")
    public Map<String, Object> aiIterate(@RequestBody(required = false) Map<String, Object> body) {
        return iterateExe.iterate(strOf(body, "name"), strOf(body, "description"),
                strOf(body, "direction"), strOf(body, "rules"),
                intOrNull(body, "max_rounds"));
    }

    /** Integer 参数位（缺省 null = 编排层取缺省轮次）。 */
    private static Integer intOrNull(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? null : Integer.parseInt(String.valueOf(v).strip());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** NDJSON 行：必须带 \n 终止符——ResponseBodyEmitter.send 对 String 原样写出，
     * 缺换行会让多事件拼成一行（CI 实测：readTree 只取首对象，前端按 \n 切行解析失败）。 */
    private static String ndjson(Object value) {
        try {
            return new ObjectMapper().writeValueAsString(value) + "\n";
        } catch (Exception e) {
            throw new IllegalStateException("json serialize failed", e);
        }
    }

    private static int intOf(Map<String, Object> body, String key, int fallback) {
        Object v = body == null ? null : body.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).strip());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static String strOf(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null || "null".equals(String.valueOf(v)) ? ""
                : String.valueOf(v).strip();
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static List<String> strList(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        if (!(v instanceof List<?> list)) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    private static LocalDate date(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank() || "null".equals(String.valueOf(raw))) {
            return null;
        }
        try {
            return LocalDate.parse(String.valueOf(raw));
        } catch (RuntimeException e) {
            throw new BizException("STRATEGY-002",
                    "as_of 不是合法日期: " + raw);
        }
    }
}
