package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.BacktestErrors;
import com.cosine.stock.domain.backtest.BuiltinPositionPolicies;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 策略回测请求参数面（api-contract §2.8 / TSP StrategyBacktestRequest 同字段集，
 * 票 M4-03）：stream Query、/strategy/run 体、/strategy/cancel 的 {qs} 三条入口
 * 共用同一解析与 job key 摘要口径——cancel 按参数重算 key 必须与 stream 逐字节
 * 一致（TSP 同款约束）。
 *
 * <p>解析纪律（连接前 4xx 预检约定）：非法 JSON params/overrides、坏日期、未知
 * 枚举值 → 400（{@code detail} 同 message，GlobalExceptionHandler 映射）；
 * {@code signal_next_minute} 仅限 exit_fill 且须先开 {@code minute_fill=true}
 * （TSP strategy.py 同校验）；非空 {@code regime_filter}（行情仓库 regime 数据面
 * 未接入）fail-closed 400。{@code minute_fill=true} 的运行期闸门（Pro+ 能力、
 * 本地分钟K覆盖）在 {@code BacktestJobExe} 执行期前置。
 *
 * <p>job key 摘要：TSP _make_job_key 同字段序 {@code |} 连接后 md5 前 12 位
 * （数值字段经统一格式化——stream 侧解析值与 cancel 侧重解析值必须同形）。
 */
public final class BacktestRequests {

    /** 端点参数校验错误码（GlobalExceptionHandler 映射 400）。 */
    public static final String ERR_PARAM = BacktestErrors.PARAM_INVALID;

    /** 成交口径（TSP Literal["close_t","open_t","open_t+1","signal_next_minute"]；
     * open_t 仅限入场侧，signal_next_minute 仅限 exit_fill）。 */
    public record FillPolicy(String value) {
        public boolean isOpenTPlus1() {
            return "open_t+1".equals(value);
        }
    }

    /**
     * 解析后的全参数集（缺省值 = TSP BaseModel/stream Query 默认）。
     * paramsJson/overridesJson/regimeJson 保留<b>原始字符串</b>（job key 摘要
     * 与 TSP 同口径；结构化值按需另行解析）。
     */
    public record StrategyParams(
            String strategyId,
            List<String> symbols,
            LocalDate start,
            LocalDate end,
            String paramsJson,
            String overridesJson,
            String matching,
            String entryFill,
            String exitFill,
            double feesPct,
            Double commissionPct,
            Double stampTaxPct,
            double slippageBps,
            int maxPositions,
            double maxExposurePct,
            double initialCapital,
            String positionSizing,
            String mode,
            int holdingDays,
            String assetType,
            /** M150 价格口径：qfq（缺省）| hfq（后复权；dynamic 请求层已拒）。 */
            String priceBasis,
            boolean minuteFill,
            String regimeJson,
            String positionPolicy,
            String positionPolicyParams,
            String entryFiltersJson,
            /** M147：过滤数据版本摘要（上游 filter_data_version，仅并入 job key；不改变求值） */
            String filterDataVersion,
            boolean force) {

        /** 生效入场口径：显式 entryFill 优先，否则回退 matching（TSP MatcherConfig 同式）。 */
        public String effectiveEntryFill() {
            return entryFill != null ? entryFill : matching;
        }

        /** 生效出场口径：显式 exitFill 优先，否则回退 matching；open_t 归一为
         * close_t（上游 2f27d5394：清仓口径不接受 open_t——当日开盘卖出无意义）。 */
        public String effectiveExitFill() {
            String resolved = exitFill != null ? exitFill : matching;
            return "open_t".equals(resolved) ? "close_t" : resolved;
        }

        /** overrides 结构化视图（stream 侧原始 JSON 串的解析产物；坏 JSON 已在解析期拒绝）。 */
        public Map<String, Object> overridesMap() {
            return parseJsonObject(overridesJson);
        }

        /** position_policy_params 结构化视图（M152；坏 JSON 已在 parse 拒绝）。 */
        public Map<String, Object> positionPolicyParamsMap() {
            return parseJsonObject(positionPolicyParams);
        }

        /** params 结构化视图（per-strategy 参数；键 = 策略 id）。 */
        public Map<String, Map<String, Object>> paramsMap() {
            Map<String, Object> raw = parseJsonObject(paramsJson);
            Map<String, Map<String, Object>> out = new LinkedHashMap<>();
            raw.forEach((key, value) -> {
                if (value instanceof Map<?, ?> nested) {
                    Map<String, Object> converted = new LinkedHashMap<>();
                    nested.forEach((k, v) -> converted.put(String.valueOf(k), v));
                    out.put(key, converted);
                }
            });
            return out;
        }
    }

    private BacktestRequests() {
    }

    // ── stream Query / cancel qs 解析 ─────────────────────────────────

    /** 流端点 Query 参数集（§2.8：全可省略，params/overrides/regime_filter 为 JSON 串）。 */
    public static StrategyParams fromQuery(Map<String, String> query) {
        RawQuery raw = RawQuery.of(query);
        return parse(raw);
    }

    /**
     * cancel 体 {qs} → 参数（原样回传 stream 查询串；URL 解码口径与 TSP
     * urllib.parse.parse_qs 一致：%XX 解码、{@code +} 视作空格）。
     */
    public static StrategyParams fromQs(String qs) {
        if (qs == null || qs.isBlank()) {
            throw new BizException(ERR_PARAM, "qs is required");
        }
        Map<String, String> query = new LinkedHashMap<>();
        for (String pair : qs.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            query.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return parse(RawQuery.of(query));
    }

    /** /strategy/run JSON 体（Map 形态透传）→ 同一参数面。 */
    public static StrategyParams fromBody(Map<String, Object> body) {
        ObjectMapper mapper =
                new ObjectMapper();
        RawQuery raw = new RawQuery(new LinkedHashMap<>());
        for (Map.Entry<String, Object> e : body.entrySet()) {
            Object value = e.getValue();
            if (value == null) {
                continue;
            }
            // 结构化值（params/overrides/regime_filter 为嵌套对象）序列化回 JSON 串，
            // 与 stream Query 的「JSON 字符串」形态归一（job key 摘要同口径）
            raw.values.put(e.getKey(), value instanceof Map || value instanceof List
                    ? toJson(mapper, value) : String.valueOf(value));
        }
        // symbols 为 JSON 数组：体侧直取字符串列表（逗号串兼容）
        Object symbols = body.get("symbols");
        raw.symbols = symbols instanceof List<?> list
                ? list.stream().map(String::valueOf).map(String::trim).filter(s -> !s.isEmpty()).toList()
                : null;
        return parse(raw);
    }

    private static String toJson(ObjectMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new BizException(ERR_PARAM, "cannot serialize " + value);
        }
    }

    /** 原始字符串查询面（stream Map / run 体归一化载体）。 */
    private static final class RawQuery {
        private final Map<String, String> values;
        private List<String> symbols;

        private RawQuery(Map<String, String> values) {
            this.values = values;
        }

        static RawQuery of(Map<String, String> query) {
            return new RawQuery(new LinkedHashMap<>(query));
        }

        String get(String key) {
            String value = values.get(key);
            return value == null || value.isBlank() ? null : value.trim();
        }

        String get(String key, String defaultValue) {
            String value = get(key);
            return value != null ? value : defaultValue;
        }

        Double optDouble(String key) {
            String value = get(key);
            if (value == null) {
                return null;
            }
            // 可选成本参数：缺省/空串 → null（与 stream 侧 float | None 口径一致，
            // 保证 job key 对齐——TSP _get_opt_float 同语义）；解析失败 400 而非裸 NFE（审查 S3）
            try {
                return Double.parseDouble(value);
            } catch (NumberFormatException e) {
                throw new BizException(ERR_PARAM, key + " must be a number: " + value);
            }
        }
    }

    private static StrategyParams parse(RawQuery raw) {
        String strategyId = raw.get("strategy_id");
        List<String> symbols = raw.symbols != null ? raw.symbols : splitSymbols(raw.get("symbols"));
        LocalDate start = parseDate(raw.get("start"), "start");
        LocalDate end = parseDate(raw.get("end"), "end");
        String paramsJson = raw.get("params");
        String overridesJson = raw.get("overrides");
        String regimeJson = raw.get("regime_filter");
        // 坏 JSON fail-closed（连接前 4xx 预检 detail 约定）
        parseJsonObject(paramsJson);
        parseJsonObject(overridesJson);
        String matching = raw.get("matching", "open_t+1");
        String entryFill = raw.get("entry_fill");
        String exitFill = raw.get("exit_fill");
        double feesPct = parseDouble(raw.get("fees_pct"), 0.0002, "fees_pct");
        Double commissionPct = raw.optDouble("commission_pct");
        Double stampTaxPct = raw.optDouble("stamp_tax_pct");
        double slippageBps = parseDouble(raw.get("slippage_bps"), 5.0, "slippage_bps");
        int maxPositions = (int) parseDouble(raw.get("max_positions"), 10, "max_positions");
        double maxExposurePct = parseDouble(raw.get("max_exposure_pct"), 1.0, "max_exposure_pct");
        double initialCapital = parseDouble(raw.get("initial_capital"), 1_000_000.0, "initial_capital");
        String positionSizing = raw.get("position_sizing", "equal");
        String mode = raw.get("mode", "position");
        int holdingDays = (int) parseDouble(raw.get("holding_days"), 5, "holding_days");
        String assetType = raw.get("asset_type", "stock");
        // 求值资产面（checkpoint §三十八）：stock|etf 二选一（index 无回测面——
        // 上游 pydantic Literal["stock","etf"] 同口径）；其余 400 不静默落个股表
        if (!"stock".equals(assetType) && !"etf".equals(assetType)) {
            throw new BizException(ERR_PARAM,
                    "asset_type must be 'stock' or 'etf': " + assetType);
        }
        boolean minuteFill = Boolean.parseBoolean(raw.get("minute_fill", "false"));
        String positionPolicy = raw.get("position_policy");
        String positionPolicyParams = raw.get("position_policy_params");
        // M142：entry_filters（JSON 串，stream Query / 体嵌套对象经 fromBody 归一）
        // ——结构校验 loud 400（op 集/条数/长度/未知键，上游 pydantic 同语义）；
        // 语义校验（表/字段/dtype）执行期装门 loud
        String entryFiltersJson = raw.get("entry_filters");
        BacktestEntryFilters.parse(entryFiltersJson);
        // M147：价格口径与快照面显式拒绝——上游 BacktestPriceBasis 三档
        // （qfq/hfq/dynamic）与 DailySnapshotRef，本仓只有 qfq 日线口径。此前
        // 完全不读这两个键：调用方传 hfq 拿到的是前复权结果且无任何提示
        // （长区间复权口径差别是数量级级别，静默按 qfq 跑比拒绝更贵）。
        // M150：qfq（缺省）/ hfq（后复权，面板 × total + 整手回交易所口径）放行；
        // dynamic 需交易所报价回放（上游 dynamic_daily），本仓未移植 → 显式拒绝
        String priceBasis = raw.get("price_basis", "qfq");
        if (priceBasis == null || priceBasis.isBlank()) {
            priceBasis = "qfq";
        }
        if ("dynamic".equals(priceBasis)) {
            throw new BizException(ERR_PARAM,
                    "price_basis=dynamic（动态复权）需要交易所报价回放，本仓未支持（显式拒绝，不静默按前复权跑）");
        }
        if (!"qfq".equals(priceBasis) && !"hfq".equals(priceBasis)) {
            throw new BizException(ERR_PARAM, "price_basis must be qfq or hfq: " + priceBasis);
        }
        String snapshot = raw.get("snapshot");
        if (snapshot != null && !snapshot.isBlank() && !"null".equals(snapshot)) {
            throw new BizException(ERR_PARAM,
                    "snapshot（每日快照回测）不在本仓支持范围（无快照存储面；显式拒绝）");
        }
        String filterDataVersion = raw.get("filter_data_version");
        if (filterDataVersion != null && filterDataVersion.isBlank()) {
            filterDataVersion = null;
        }
        boolean force = optBool(raw, "force");

        // 策略化仓位（M152）：position_sizing=policy + position_policy 内置 id 组合
        // 放行（引擎按当日 ctx 计算候选权重 + 预算缩放，compute 抛错/输出非法当日
        // 回退等权并计数）；定义面上游是用户 .py + exec，本仓以 builtin 注册表等价
        // 承接（BuiltinPositionPolicies），用户自写 Python 面登记为实现偏差
        if (positionPolicy != null && positionPolicy.isBlank()) {
            positionPolicy = null;
        }
        if ("policy".equals(positionSizing) && positionPolicy == null) {
            throw new BizException(ERR_PARAM,
                    "position_sizing=policy 需要同时提供 position_policy（内置策略: "
                            + String.join(", ", BuiltinPositionPolicies.IDS) + "）");
        }
        if (positionPolicy != null && !"policy".equals(positionSizing)) {
            throw new BizException(ERR_PARAM,
                    "position_policy 需要搭配 position_sizing=policy 使用: " + positionPolicy);
        }
        if (positionPolicy != null && !BuiltinPositionPolicies.IDS.contains(positionPolicy)) {
            throw new BizException(ERR_PARAM,
                    "position_policy 未知: " + positionPolicy + "（内置策略: "
                            + String.join(", ", BuiltinPositionPolicies.IDS) + "）");
        }
        // M151：hfq × minute_fill 放行——分钟细化价在引擎侧按 scale 双向换算
        //（参考线回交易所口径比对、细化价乘回面板空间；BacktestEngine.refill /
        // minuteTriggerPrice 上游 _refill/_minute_trigger_price 同式）
        validate(strategyId, matching, entryFill, exitFill, positionSizing, mode,
                maxPositions, minuteFill, regimeJson);
        // 布尔解析容错（TSP _get_opt_bool 注释同因：stream/cancel 两端解析不一致
        // 会导致 job key 失配、cancel 停止按钮失效——严格解析保证两端同形）
        parseJsonObject(positionPolicyParams);
        return new StrategyParams(strategyId, symbols, start, end, paramsJson, overridesJson,
                matching, entryFill, exitFill, feesPct, commissionPct, stampTaxPct, slippageBps,
                maxPositions, maxExposurePct, initialCapital, positionSizing, mode, holdingDays,
                assetType, priceBasis, minuteFill, regimeJson, positionPolicy, positionPolicyParams,
                entryFiltersJson, filterDataVersion, force);
    }

    /** TSP _get_opt_bool：严格布尔解析（true/1/false/0），坏值 400 保证两端 key 同形。 */
    private static boolean optBool(RawQuery raw, String key) {
        String value = raw.get(key);
        if (value == null) {
            return false;
        }
        if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value) || "0".equals(value)) {
            return false;
        }
        throw new BizException(ERR_PARAM, key + " must be a boolean: " + value);
    }

    private static void validate(String strategyId, String matching, String entryFill,
                                 String exitFill, String positionSizing, String mode,
                                 int maxPositions, boolean minuteFill, String regimeJson) {
        if (strategyId == null || strategyId.isBlank()) {
            throw new BizException(ERR_PARAM, "strategy_id is required");
        }
        for (String[] pair : new String[][] {
                {matching, "matching"}, {entryFill, "entry_fill"}, {exitFill, "exit_fill"}}) {
            String value = pair[0];
            boolean exitSlot = "exit_fill".equals(pair[1]);
            // open_t 仅限入场侧（matching/entry_fill）；exit 档 Literal 不变
            if (value == null || "close_t".equals(value) || "open_t+1".equals(value)
                    || ("open_t".equals(value) && !exitSlot)) {
                continue;
            }
            if ("signal_next_minute".equals(value) && exitSlot) {
                continue;
            }
            throw new BizException(ERR_PARAM, exitSlot
                    ? pair[1] + " must be close_t, open_t+1 or signal_next_minute: " + value
                    : pair[1] + " must be close_t, open_t or open_t+1: " + value);
        }
        // 分钟触发出场须先开分钟精确成交（TSP strategy.py 同校验：
        // 「触发后下一分钟成交需要先开启分钟成交」）
        if ("signal_next_minute".equals(exitFill) && !minuteFill) {
            throw new BizException(ERR_PARAM, "触发后下一分钟成交需要先开启分钟成交");
        }
        if (!"equal".equals(positionSizing) && !"score_weight".equals(positionSizing)
                && !"policy".equals(positionSizing)) {
            throw new BizException(ERR_PARAM,
                    "position_sizing must be equal, score_weight or policy: " + positionSizing);
        }
        if (!"position".equals(mode) && !"full".equals(mode)) {
            throw new BizException(ERR_PARAM, "mode must be position or full: " + mode);
        }
        if (maxPositions < 1) {
            throw new BizException(ERR_PARAM, "max_positions must be >= 1");
        }
        if (regimeJson != null && !"null".equals(regimeJson)) {
            Map<String, Object> regime = parseJsonObject(regimeJson);
            if (!regime.isEmpty()) {
                throw new BizException(ERR_PARAM, "regime_filter 数据面未接入（M4 不支持）");
            }
        }
    }

    // ── job key 摘要（TSP _make_job_key 同字段序） ──────────────────── */

    /**
     * TSP _make_job_key 字段序 canonical 串（{@code |} 连接）。
     * 数值统一 {@code 双精度字符串化}——stream 与 cancel 两侧解析同一数值后必同形。
     */
    public static String canonicalKeyPayload(StrategyParams p) {
        return String.join("|",
                nvl(p.strategyId()),
                p.symbols() == null || p.symbols().isEmpty() ? "" : String.join(",", p.symbols()),
                nvl(p.start() == null ? null : p.start().toString()),
                nvl(p.end() == null ? null : p.end().toString()),
                nvl(p.matching()),
                nvl(p.entryFill()),
                nvl(p.exitFill()),
                Double.toString(p.feesPct()),
                Double.toString(p.slippageBps()),
                Integer.toString(p.maxPositions()),
                Double.toString(p.maxExposurePct()),
                Double.toString(p.initialCapital()),
                nvl(p.positionSizing()),
                nvl(p.paramsJson()),
                nvl(p.overridesJson()),
                nvl(p.mode()),
                Integer.toString(p.holdingDays()),
                p.commissionPct() == null ? "" : Double.toString(p.commissionPct()),
                p.stampTaxPct() == null ? "" : Double.toString(p.stampTaxPct()),
                nvl(p.assetType()),
                Boolean.toString(p.minuteFill()),
                nvl(p.regimeJson()),
                nvl(p.positionPolicy()),
                nvl(p.positionPolicyParams()),
                "force=" + p.force(),
                // M142：entry_filters 尾缀并入摘要（上游 raw += json.dumps 同位——
                // 不同过滤参数不同 job，cancel 侧同口径保证两端同形）
                nvl(p.entryFiltersJson()),
                // M147：filter_data_version 尾缀（上游 raw += json.dumps([...]) 同位）
                nvl(p.filterDataVersion()),
                // M150：price_basis 只在非 qfq 时并入（上游 `if price_basis != "qfq"`
                // 同位——qfq 存量 job key 逐字节不变，cancel 两侧仍同形）
                "qfq".equals(p.priceBasis()) || p.priceBasis() == null
                        ? "" : "price_basis=" + p.priceBasis());
    }

    // ── 小工具 ────────────────────────────────────────────────────────

    private static List<String> splitSymbols(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            return List.of();
        }
        return Arrays.stream(commaSeparated.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static LocalDate parseDate(String value, String field) {
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new BizException(ERR_PARAM, field + " must be ISO date (yyyy-MM-dd): " + value);
        }
    }

    private static double parseDouble(String value, double defaultValue, String field) {
        if (value == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            throw new BizException(ERR_PARAM, field + " must be a number: " + value);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObject(String json) {
        if (json == null || json.isBlank() || "null".equals(json)) {
            return Map.of();
        }
        try {
            Object node = new ObjectMapper()
                    .readValue(json, Object.class);
            if (node instanceof Map) {
                return (Map<String, Object>) node;
            }
            throw new BizException(ERR_PARAM, "expected JSON object: " + json);
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(ERR_PARAM, "invalid JSON: " + e.getMessage());
        }
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    /** 供测试构造参数面（builder-free 直造）。 */
    public static StrategyParams minimal(String strategyId) {
        return new StrategyParams(strategyId, new ArrayList<>(), null, null, null, null,
                "open_t+1", null, null, 0.0002, null, null, 5.0, 10, 1.0, 1_000_000.0,
                "equal", "position", 5, "stock", "qfq", false, null, null, null, null, null, false);
    }
}
