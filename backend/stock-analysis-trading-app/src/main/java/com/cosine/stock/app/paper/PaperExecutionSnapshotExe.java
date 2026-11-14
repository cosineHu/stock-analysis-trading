package com.cosine.stock.app.paper;

import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParamType;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.stereotype.Component;

/**
 * 执行通道快照冻结（票01；对偶上游 custom/paper_execution/snapshot.py）：
 * 把一份策略执行配置冻结为不可变快照（16 键）+ 64hex revision——绑定后
 * 信号计算只读快照，策略定义/参数变化通过 revision 复检暴露。
 *
 * <p><b>拒绝不钳制</b>（上游 :134-243 逐条；README:22「回测会自动钳制参数，
 * 快照必须拒绝」）：未知键 / 参数越界 / ETF·minute·position_policy /
 * close fills / mode≠position / position_sizing 白名单外 / 风控字段越界 /
 * take-profit 配对残缺 / score 门倒挂 / max_positions·exposure 越界 /
 * 费率越界 → 域 409（中文文案逐字族）。
 *
 * <p>本仓化（spec 偏差登记）：definition_revision =
 * {@code sha256(strategyId + paramsSchema + 评估类名)}——不变量是重启/重载
 * 稳定 + 变更可检，不做 Python 字节码兼容；dependencies 恒空 map（本仓无
 * 自定义因子文件依赖面）。mined Python 候选与 csg_ 自定义信号 fail-closed
 * 拒绝（无 Java 评估面）。
 *
 * <p><b>组合感知（checkpoint §三十二，§十二诚实边界末项收口）</b>：组合 id
 * 经 CompositeStrategyStore 解析——schema/参数冻结走组合 META
 * （merge_mode/min_confirm），revision = 组合定义面 hash（children 换子/
 * 权重/顺序变更即变）；tick 侧逐子评估融合（见 PaperExecutionTickExe）。
 */
@Component
public class PaperExecutionSnapshotExe {

    /** 上游 DIFFERENCES（snapshot.py:21-27）逐字——preview/get 响应携带。 */
    public static final List<String> DIFFERENCES = List.of(
            "跟单按已确认日线产生信号、次日开盘由模拟盘撮合，不回填历史",
            "模拟盘有最低佣金 5 元（回测没有），同参数下成本与回测存在差异",
            "下单时按当时点的资金与参考价确定仓位，跳空/资金/T+1/顺延都会造成与回测的差异",
            "保护性风控只在实时快照新鲜时检查，无法回放盘中路径；次日开盘单按模拟盘盘后口径记账",
            "回测期末强平不在跟单中应用；历史报告未保存代码版本，只能按当前策略定义校验");

    private static final Set<String> SIZING_MODES = Set.of("equal", "score_weight");
    private static final Set<String> ALLOWED_CONFIG_KEYS = Set.of(
            "strategy_id", "params", "overrides", "symbols", "fees_pct", "commission_pct",
            "stamp_tax_pct", "slippage_bps", "initial_capital", "max_positions",
            "max_exposure_pct", "position_sizing", "mode", "entry_fill", "exit_fill",
            "matching", "entry_signals", "exit_signals", "score_min", "score_max",
            "asset_type", "timeframe", "minute_fill", "regime_filter", "position_policy",
            "position_policy_params", "basic_filter", "timing_mode", "label",
            // 风控六字段（上游 StrategyBacktestConfig dataclass 字段本就含——config 顶层可传）
            "stop_loss", "take_profit", "trailing_stop",
            "trailing_take_profit_activate", "trailing_take_profit_drawdown", "max_hold_days");

    private final StrategyRegistry registry;
    private final CompositeStrategyStore compositeStore;

    public PaperExecutionSnapshotExe(StrategyRegistry registry,
                                     CompositeStrategyStore compositeStore) {
        this.registry = registry;
        this.compositeStore = compositeStore;
    }

    /** 冻结结果：snapshot + revision（64hex）+ differences。 */
    public record Frozen(Map<String, Object> snapshot, String revision) { }

    /** 策略定义视图（builtin/组合统一面：schema + revision，checkpoint §三十二）。 */
    private record PaperDef(String name, List<StrategyParam> schema, String revision) { }

    /** builtin 优先、组合库兜底的统一解析；双缺失 → 策略不存在（fail-closed）。 */
    private PaperDef resolveDef(String strategyId) {
        BuiltinStrategy builtin = registry.find(strategyId).orElse(null);
        if (builtin != null) {
            return new PaperDef(builtin.name(), builtin.paramsSchema(), definitionRevision(builtin));
        }
        CompositeStrategy combo;
        try {
            combo = compositeStore.find(strategyId).orElse(null);
        } catch (RuntimeException e) {
            // 组合库 id 形态校验（requireValidId）对非组合 id 抛格式错——builtin
            // 双缺失语义保持「策略不存在」（不泄漏内部校验文案）
            throw PaperExecutionStore.domainError("策略不存在: " + strategyId);
        }
        if (combo == null) {
            throw PaperExecutionStore.domainError("策略不存在: " + strategyId);
        }
        return new PaperDef(combo.name(), combo.paramsSchema(), compositeRevision(combo));
    }

    /**
     * 组合定义 revision：id + name + schema + children（id|weight 按序）+
     * effectiveMaxHold 的 sha256——换子/权重/顺序/退出投影窗口任一变更即变
     * （上游组合 revision 走策略文件面，本仓定义即 record，对偶同不变量）。
     */
    private static String compositeRevision(CompositeStrategy combo) {
        StringBuilder payload = new StringBuilder("composite|").append(combo.id()).append('|')
                .append(combo.name()).append('|').append(combo.paramsSchema().toString())
                .append('|');
        for (CompositeStrategy.Child child : combo.children()) {
            payload.append(child.strategyId()).append('=').append(child.weight()).append(';');
        }
        payload.append('|').append(combo.effectiveMaxHold());
        return sha256Hex(payload.toString());
    }

    /**
     * 冻结快照（make_snapshot 对偶）。account 非 null（current-strategy 模式）
     * 时继承账户本金与费用三参（上游 :125-129）；config 形态按
     * ALLOWED_CONFIG_KEYS 白名单校验（未知键拒绝）。
     */
    public Frozen freeze(Map<String, Object> source, Map<String, Object> account) {
        boolean currentStrategy = account != null;
        int provided = (source.get("strategy_id") != null ? 1 : 0)
                + (source.get("candidate_id") != null ? 1 : 0)
                + (source.get("config") != null ? 1 : 0);
        if (provided > 1) {
            throw PaperExecutionStore.domainError("来源三选一：strategy_id / candidate_id / config");
        }
        if (source.get("candidate_id") != null) {
            throw PaperExecutionStore.domainError(
                    "回测候选跟单仅支持 existing_strategy 类（Python 挖掘候选仅 sidecar 可跑）");
        }
        Map<String, Object> raw = new LinkedHashMap<>();
        if (source.get("config") instanceof Map<?, ?> config) {
            for (Object k : config.keySet()) {
                if (!ALLOWED_CONFIG_KEYS.contains(String.valueOf(k))) {
                    throw PaperExecutionStore.domainError(
                            "回测配置含未知字段: " + k + "（拒绝不钳制，请修正后重试）");
                }
            }
            raw.putAll(cast(config));
        }
        String strategyId = firstNonBlank(raw.get("strategy_id"), source.get("strategy_id"));
        if (strategyId == null) {
            throw PaperExecutionStore.domainError("请选择策略或有效的策略回测配置");
        }
        PaperDef def = resolveDef(strategyId);

        if (currentStrategy) {
            raw.putIfAbsent("initial_capital", PaperLedger.num(account.get("initial_cash")));
            raw.putIfAbsent("commission_pct", PaperLedger.num(account.get("commission_pct")));
            raw.putIfAbsent("stamp_tax_pct", PaperLedger.num(account.get("stamp_tax_pct")));
            raw.putIfAbsent("slippage_bps", PaperLedger.num(account.get("slippage_bps")));
        }

        // ── 拒绝不支持形态（:134-162 族） ──
        String assetType = strOr(raw.get("asset_type"), "stock");
        String timeframe = strOr(raw.get("timeframe"), "1d");
        if (!"stock".equals(assetType) || !"1d".equals(timeframe)) {
            throw PaperExecutionStore.domainError("当前跟单仅支持 A 股日线策略");
        }
        String matching = strOr(raw.get("matching"), "open_t+1");
        String entryFill = strOr(raw.get("entry_fill"), matching);
        String exitFill = strOr(raw.get("exit_fill"), matching);
        if (!"open_t+1".equals(entryFill) || !"open_t+1".equals(exitFill)) {
            throw PaperExecutionStore.domainError(
                    "日线确认后无法按已知的当日收盘价成交，请使用买入/卖出次日开盘");
        }
        String mode = strOr(raw.get("mode"), "position");
        if (!"position".equals(mode)) {
            throw PaperExecutionStore.domainError("暂不支持独立全样本模式");
        }
        if (truthy(raw.get("minute_fill"))) {
            throw PaperExecutionStore.domainError("暂不支持分钟成交");
        }
        if (truthy(raw.get("regime_filter"))) {
            throw PaperExecutionStore.domainError("暂不支持市场环境过滤");
        }
        String positionSizing = strOr(raw.get("position_sizing"), "equal");
        if (!SIZING_MODES.contains(positionSizing)) {
            throw PaperExecutionStore.domainError("暂不支持自定义仓位策略");
        }
        if (truthy(raw.get("position_policy"))) {
            throw PaperExecutionStore.domainError("暂不支持自定义仓位策略");
        }

        // ── 参数冻结（resolve：META 缺省 ← config.params；拒绝不钳制） ──
        Map<String, Object> rawParams = raw.get("params") instanceof Map<?, ?> p ? cast(p) : Map.of();
        for (String key : rawParams.keySet()) {
            boolean known = def.schema().stream().anyMatch(sp -> sp.id().equals(key));
            if (!known) {
                throw PaperExecutionStore.domainError("未知策略参数: " + key);
            }
        }
        var domainParams = StrategyParams.of(
                def.schema(), rawParams);
        Map<String, Object> params = new LinkedHashMap<>(domainParams.asMap());
        validateRanges(def.schema(), params);

        // ── 风控字段 + overrides 组装（:184-211） ──
        Map<String, Object> overridesIn = raw.get("overrides") instanceof Map<?, ?> o ? cast(o) : Map.of();
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("stop_loss", riskField(overridesIn.get("stop_loss"), raw.get("stop_loss"),
                -1.0, 1.0, true));
        overrides.put("take_profit", riskField(overridesIn.get("take_profit"), raw.get("take_profit"),
                0.01, 5.0, false));
        overrides.put("trailing_stop", riskField(overridesIn.get("trailing_stop"), raw.get("trailing_stop"),
                0.005, 0.5, false));
        Double activate = riskField(overridesIn.get("trailing_take_profit_activate"),
                raw.get("trailing_take_profit_activate"), 0.01, 2.0, false);
        Double drawdown = riskField(overridesIn.get("trailing_take_profit_drawdown"),
                raw.get("trailing_take_profit_drawdown"), 0.005, 0.5, false);
        if ((activate == null) != (drawdown == null) || (activate != null && drawdown > activate)) {
            throw PaperExecutionStore.domainError("移动止盈参数不完整或阈值倒挂");
        }
        overrides.put("trailing_take_profit_activate", activate);
        overrides.put("trailing_take_profit_drawdown", drawdown);
        Integer maxHold = intField(overridesIn.get("max_hold_days"), raw.get("max_hold_days"), 1, 10000);
        overrides.put("max_hold_days", maxHold);
        overrides.put("entry_signals", stringList(of(raw, "entry_signals", overridesIn),
                "entry_signals"));
        overrides.put("exit_signals", stringList(of(raw, "exit_signals", overridesIn), "exit_signals"));
        overrides.put("basic_filter", overridesIn.get("basic_filter") instanceof Map<?, ?> bf ? cast(bf) : Map.of());
        overrides.put("scoring", overridesIn.get("scoring") instanceof Map<?, ?> sc ? cast(sc) : Map.of());
        overrides.put("params", params);
        overrides.put("display_limit", 0);   // 上游 :208——引擎必须返回全部命中，不截断

        Double scoreMin = scoreBound(raw.get("score_min"), "score_min");
        Double scoreMax = scoreBound(raw.get("score_max"), "score_max");
        if (scoreMin != null && scoreMax != null && scoreMin > scoreMax) {
            throw PaperExecutionStore.domainError("score_min 不能大于 score_max");
        }
        overrides.put("score_min", scoreMin);
        overrides.put("score_max", scoreMax);

        Integer maxPositions = intField(of(raw, "max_positions", overridesIn), null, 1, 50);
        if (maxPositions == null) {
            maxPositions = 10;   // 上游 :218 缺省
        }
        double maxExposure = doubleField(of(raw, "max_exposure_pct", overridesIn), 1.0);
        if (maxExposure <= 0 || maxExposure > 1) {
            throw PaperExecutionStore.domainError("max_exposure_pct 须在 (0,1]");
        }

        // ── 费用 + 本金（:229-243） ──
        double commission = doubleField(firstMap(of(raw, "fees", overridesIn)).getOrDefault(
                "commission_pct", or(raw.get("commission_pct"), raw.get("fees_pct"), 0.0002)), 0.0002);
        double stamp = doubleField(firstMap(of(raw, "fees", overridesIn)).getOrDefault(
                "stamp_tax_pct", or(raw.get("stamp_tax_pct"), null, 0.0)), 0.0);
        double slippage = doubleField(firstMap(of(raw, "fees", overridesIn)).getOrDefault(
                "slippage_bps", or(raw.get("slippage_bps"), null, 5.0)), 5.0);
        validateFee("commission_pct", commission, 0.0, 0.01);
        validateFee("stamp_tax_pct", stamp, 0.0, 0.05);
        validateFee("slippage_bps", slippage, 0.0, 200.0);
        double initialCapital = doubleField(raw.get("initial_capital"), 1_000_000.0);
        if (initialCapital < 1 || initialCapital > 1e12) {
            throw PaperExecutionStore.domainError("initial_capital 须在 [1, 1e12]");
        }

        List<String> symbols = raw.get("symbols") == null ? null
                : stringList(raw.get("symbols"), "symbols");
        if (symbols != null && symbols.isEmpty()) {
            throw PaperExecutionStore.domainError("symbols 不能为空列表");
        }

        Map<String, Object> fees = new LinkedHashMap<>();
        fees.put("commission_pct", commission);
        fees.put("stamp_tax_pct", stamp);
        fees.put("slippage_bps", slippage);

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("strategy_id", strategyId);
        snapshot.put("name", def.name());
        snapshot.put("params", params);
        snapshot.put("overrides", overrides);
        snapshot.put("symbols", symbols);
        snapshot.put("asset_type", "stock");
        snapshot.put("timeframe", "1d");
        snapshot.put("entry_fill", "open_t+1");
        snapshot.put("exit_fill", "open_t+1");
        snapshot.put("fees", fees);
        snapshot.put("initial_capital", initialCapital);
        snapshot.put("max_positions", maxPositions);
        snapshot.put("max_exposure_pct", maxExposure);
        snapshot.put("position_sizing", positionSizing);
        snapshot.put("dependencies", new LinkedHashMap<>());   // 本仓无自定义因子文件依赖面（spec 偏差）
        snapshot.put("definition_revision", def.revision());
        snapshot.put("source", strOr(raw.get("label"), currentStrategy ? "当前策略配置" : "回测配置"));

        return new Frozen(snapshot, digest(snapshot));
    }

    /** revision 复检（check_revision 对偶）：定义面 hash 不一致 → 409。 */
    public void checkRevision(Map<String, Object> snapshot) {
        String strategyId = String.valueOf(snapshot.get("strategy_id"));
        String expected;
        try {
            expected = resolveDef(strategyId).revision();
        } catch (RuntimeException e) {
            // 定义面消失（组合删除/策略下架）同「已变更」语义：重新预览并绑定
            throw PaperExecutionStore.domainError("策略定义已变更，请重新预览并绑定");
        }
        if (!expected.equals(String.valueOf(snapshot.get("definition_revision")))) {
            throw PaperExecutionStore.domainError("策略定义已变更，请重新预览并绑定");
        }
    }

    /**
     * definition_revision（上游 :97-116 的本仓对偶）：sha256(strategyId +
     * paramsSchema JSON + 评估类名)。稳定于重启/重载；策略定义（schema 或
     * 实现类）变化即变。
     */
    public static String definitionRevision(BuiltinStrategy strategy) {
        StringBuilder payload = new StringBuilder();
        payload.append(strategy.id()).append('|').append(strategy.name()).append('|')
                .append(strategy.paramsSchema().toString()).append('|')
                .append(strategy.getClass().getName());
        return sha256Hex(payload.toString());
    }

    /** canonical JSON digest（键排序递归；上游 digest :38-41 的自洽对偶）。 */
    public static String digest(Object value) {
        try {
            Object canonical = canonicalize(value);
            var mapper = new ObjectMapper();
            return sha256Hex(mapper.writeValueAsString(canonical));
        } catch (Exception e) {
            throw new IllegalStateException("digest failed", e);
        }
    }

    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new TreeMap<>();
            for (var e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), canonicalize(e.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonicalize(item));
            }
            return out;
        }
        return value;
    }

    public static String sha256Hex(String payload) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("sha256 unavailable", e);
        }
    }

    // ── 校验 helpers ──

    private static void validateRanges(List<StrategyParam> schema, Map<String, Object> params) {
        for (StrategyParam p : schema) {
            Object value = params.get(p.id());
            if (value == null) {
                continue;
            }
            switch (p.type()) {
                case FLOAT, INT -> {
                    if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())) {
                        throw PaperExecutionStore.domainError("参数 " + p.id() + " 须为有限数值");
                    }
                    if (p.min() != null && n.doubleValue() < p.min()
                            || p.max() != null && n.doubleValue() > p.max()) {
                        throw PaperExecutionStore.domainError("参数 " + p.id() + " 超出范围 ["
                                + p.min() + ", " + p.max() + "]（拒绝不钳制）");
                    }
                    if (p.type() == StrategyParamType.INT
                            && n.doubleValue() != Math.floor(n.doubleValue())) {
                        throw PaperExecutionStore.domainError("参数 " + p.id() + " 须为整数");
                    }
                }
                case BOOL -> {
                    if (!(value instanceof Boolean)) {
                        throw PaperExecutionStore.domainError("参数 " + p.id() + " 须为布尔");
                    }
                }
                default -> {
                    if (!(value instanceof String) && !(value instanceof Map) && !(value instanceof List)) {
                        throw PaperExecutionStore.domainError("参数 " + p.id() + " 类型不合法");
                    }
                }
            }
        }
    }

    /** 风控字段（上游 :184-198）：非 stop_loss 的百分比先 abs 再 range（回测归一同口径）。 */
    private static Double riskField(Object primary, Object fallback, double lo, double hi,
                                    boolean keepSign) {
        Object value = primary != null ? primary : fallback;
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw PaperExecutionStore.domainError("风控字段须为有限数值");
        }
        double v = n.doubleValue();
        double check = keepSign ? v : Math.abs(v);
        if (check < lo || check > hi) {
            throw PaperExecutionStore.domainError("风控字段超出范围 (" + lo + ", " + hi + ")");
        }
        return PaperRules.round(keepSign ? v : Math.abs(v), 6);
    }

    private static Integer intField(Object value, Object fallback, int lo, int hi) {
        Object v = value != null ? value : fallback;
        if (v == null) {
            return null;
        }
        if (!(v instanceof Number n) || n.doubleValue() != Math.floor(n.doubleValue())) {
            throw PaperExecutionStore.domainError("字段须为整数");
        }
        int i = n.intValue();
        if (i < lo || i > hi) {
            throw PaperExecutionStore.domainError("字段超出范围 [" + lo + ", " + hi + "]");
        }
        return i;
    }

    private static Double scoreBound(Object value, String key) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())
                || n.doubleValue() <= 0 || n.doubleValue() >= 100) {
            throw PaperExecutionStore.domainError(key + " 须在 (0,100)");
        }
        return n.doubleValue();
    }

    private static void validateFee(String key, double value, double lo, double hi) {
        if (value < lo || value > hi) {
            throw PaperExecutionStore.domainError(key + " 超出合理范围 (" + lo + "~" + hi + ")");
        }
    }

    private static List<String> stringList(Object value, String key) {
        if (value == null) {
            return new ArrayList<>();
        }
        if (!(value instanceof List<?> list)) {
            throw PaperExecutionStore.domainError(key + " 须为字符串列表");
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            String s = String.valueOf(item);
            if (s.isBlank()) {
                throw PaperExecutionStore.domainError(key + " 含空字符串");
            }
            out.add(s);
        }
        return out;
    }

    private static double doubleField(Object value, double fallback) {
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw PaperExecutionStore.domainError("字段须为有限数值");
        }
        return n.doubleValue();
    }

    private static Map<String, Object> firstMap(Object value) {
        return value instanceof Map<?, ?> m ? cast(m) : Map.of();
    }

    private static Object of(Map<String, Object> raw, String key, Map<String, Object> overrides) {
        return raw.containsKey(key) ? raw.get(key) : overrides.get(key);
    }

    private static Object or(Object primary, Object secondary, Object fallback) {
        if (primary != null) {
            return primary;
        }
        if (secondary != null) {
            return secondary;
        }
        return fallback;
    }

    private static String strOr(Object value, String fallback) {
        return value instanceof String s && !s.isBlank() ? s : fallback;
    }

    private static String firstNonBlank(Object a, Object b) {
        if (a instanceof String s && !s.isBlank()) {
            return s;
        }
        if (b instanceof String s && !s.isBlank()) {
            return s;
        }
        return null;
    }

    /** Python 真值语义（上游 `if config.get(...):`——非空即真，空集合/空串/零为假）。 */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            return !s.isBlank();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (value instanceof List<?> l) {
            return !l.isEmpty();
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }
}
