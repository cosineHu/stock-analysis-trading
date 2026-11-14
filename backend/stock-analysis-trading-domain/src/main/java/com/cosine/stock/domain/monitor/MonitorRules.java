package com.cosine.stock.domain.monitor;

import com.cosine.stock.client.exception.MonitorErrors;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 监控规则领域模型（票 M3-03）——纯函数 normalize / validate / runtimeWarning，
 * 语义逐条镜像 TSP app/strategy/monitor_rules.py（port-trace 同票登记）。
 * 不知道：HTTP、存储、评估引擎（引擎为票05）。
 *
 * <p>规则以「完整形状 Map」为载体（api-contract §2.7 MonitorRule 全字段），
 * 与 jsonb 存储一一对应：{@link #normalize} 补全缺省字段（TSP normalize 同序），
 * {@link #validate} fail-closed（TSP validate 同语义，非法即 BizException 400），
 * 校验序 = normalize → validate（调用方职责，见 app 层 MonitorRuleExe）。
 *
 * <p>与 TSP 的语义差异（均有据）：
 * <ul>
 *   <li>TSP 对 {@code scope=sector} 直接拒收（板块 JOIN 未实现，防告警风暴）；
 *       本票按工单契约为<b>可存 + runtime_warning 声明</b>（规则可存但如实声明
 *       不静默失效，评估降级由票05 承接）；</li>
 *   <li>TSP 对 {@code type=ladder} 无 DEPTH5 能力拒收 403、对分时信号无能力拒收
 *       403——本仓无「套餐能力」概念，等价数据面缺口走 runtime_warning（分时/
 *       信号列），ladder 的 fuyao 官方池面已由票 M3-02 建成故照常接收；</li>
 *   <li>阈值字段白名单 = 本仓 M2 指标真实面（{@link MonitorRuleFields}），
 *       非 TSP 全量 ALLOWED_FIELDS——未接线列 fail-closed 400 而非静默存废规则。</li>
 * </ul>
 */
public final class MonitorRules {

    /** TSP ID_RE：规则 id 形态（客户端提供或服务端 uuid hex 兜底，均须匹配）。 */
    public static final Pattern ID_RE = Pattern.compile("^[a-z0-9_]{1,40}$");

    /** 策略类通知事件（TSP STRATEGY_NOTIFY_EVENTS）。 */
    public static final Set<String> STRATEGY_NOTIFY_EVENTS = Set.of(
            "buy_signal", "sell_signal", "pool_entry", "pool_exit");

    /** ladder 封单口径 / volume_delta 量额口径的 metric 枚举（TSP 同名常量）。 */
    public static final Set<String> LADDER_METRICS = Set.of("sealed_vol", "sealed_amount");
    public static final Set<String> VD_METRICS = Set.of("volume", "amount");

    /** 文本/集合规模护栏（票01 note 同款廉价护栏，防存储与响应放大）。 */
    public static final int MAX_NAME_LENGTH = 64;
    public static final int MAX_MESSAGE_LENGTH = 200;
    public static final int MAX_WEBHOOK_URL_LENGTH = 512;
    public static final int MAX_SYMBOLS = 500;
    /** index 资产仅支持的条件类型（TSP validate 组合约束镜像）。 */
    private static final Set<String> INDEX_TYPES = Set.of("signal", "price");

    private static final Set<String> UP_DOWN_DIRECTIONS = Set.of("up", "down");
    private static final Set<String> ABNORMAL_DIRECTIONS = Set.of("up", "down", "both");
    private static final Set<String> STRATEGY_DIRECTIONS = Set.of("entry", "exit", "both");
    private static final Set<String> SECTOR_KINDS = Set.of("index", "concept", "industry");
    private static final Set<String> SECTOR_TRIGGERS = Set.of("change_pct", "momentum");
    private static final Set<Integer> SECTOR_WINDOWS = Set.of(1, 3, 5, 10, 15);
    private static final Set<String> ABNORMAL_WINDOWS = Set.of("any", "3d", "10d", "30d");
    private static final Set<String> ASSET_TYPES = Set.of("stock", "etf", "index");
    private static final Set<String> WEBHOOK_CHANNELS = Set.of("feishu", "wecom", "custom", "email");
    private static final Set<String> VD_BASIC_FILTER_KEYS = Set.of(
            "price_min", "price_max", "market_cap_min", "float_cap_min", "float_cap_max",
            "amount_min", "exclude_st");

    /** volume_delta 基础过滤默认值（TSP VD_BASIC_FILTER_DEFAULTS 镜像）。 */
    private static final Map<String, Object> VD_BASIC_FILTER_DEFAULTS = Map.of(
            "price_min", 3,
            "price_max", 300,
            "market_cap_min", 10e8,
            "amount_min", 0.2e8,
            "exclude_st", true);

    /** 阈值 ops（truth 单列在 conditions 校验里）。 */
    private static final Set<String> THRESHOLD_OPS = Set.of(">", ">=", "<", "<=", "==", "!=");

    private MonitorRules() {
    }

    // ─────────────────────────────────────────────── normalize（补缺省，不校验）

    /**
     * 补全缺省字段并清理跨类型残留（TSP normalize 全量镜像，注释保留其语义）。
     * 不做合法性判断——调用方随后必须 validate。
     */
    public static Map<String, Object> normalize(Map<String, Object> input) {
        Map<String, Object> r = new LinkedHashMap<>(input == null ? Map.of() : input);
        String type = strictText(r.get("type"));
        r.putIfAbsent("enabled", true);
        r.putIfAbsent("asset_type", "stock");
        // sector/abnormal/volume_delta 默认全市场（sector 随后强制 all；abnormal 支持指定标的）
        r.putIfAbsent("scope", "sector".equals(type) || "abnormal".equals(type)
                || "volume_delta".equals(type) ? "all" : "symbols");
        r.putIfAbsent("symbols", new ArrayList<>());
        r.putIfAbsent("group_id", null);
        // watchlist_group 作用域: 成员动态来自分组, symbols 不参与; 其他作用域清掉残留 group_id
        if ("watchlist_group".equals(r.get("scope"))) {
            r.put("symbols", new ArrayList<>());
        } else {
            r.put("group_id", null);
        }
        r.putIfAbsent("sector", null);
        r.putIfAbsent("sector_kind", null);
        r.putIfAbsent("sector_targets", new ArrayList<>());
        r.putIfAbsent("sector_trigger", "change_pct");
        r.putIfAbsent("threshold_pct", "abnormal".equals(type) ? 70.0 : 1.0);
        r.putIfAbsent("window_minutes", 5);
        r.putIfAbsent("strategy_id", null);
        // direction 默认值: ladder/sector 用 "up", abnormal 用 "both", 其余用 "entry"
        r.putIfAbsent("direction", "ladder".equals(type) || "sector".equals(type) ? "up"
                : "abnormal".equals(type) ? "both" : "entry");
        if ("strategy".equals(type)) {
            r.putIfAbsent("score_min", null);
            r.putIfAbsent("score_max", null);
            if (r.get("notify_events") == null) {
                // 兼容统一监控上线后的旧规则: 当时实际行为是同时通知进入和移出
                r.put("notify_events", new ArrayList<>(List.of("pool_entry", "pool_exit")));
            } else {
                r.put("notify_events", new ArrayList<>(new LinkedHashSet<>(stringList(r.get("notify_events")))));
            }
        } else {
            r.remove("notify_events");
            r.remove("score_min");
            r.remove("score_max");
        }
        r.putIfAbsent("conditions", new ArrayList<>());
        // ladder 专属默认字段
        r.putIfAbsent("metric", "sealed_vol");
        r.putIfAbsent("threshold", 0);
        // volume_delta 专属默认: 冷却默认 300s（持续放量会连续多轮达标, 1h 太迟钝）
        if ("volume_delta".equals(type)) {
            if (r.get("cooldown_seconds") == null) {
                r.put("cooldown_seconds", 300);
            }
            if (!VD_METRICS.contains(strictText(r.get("metric")))) {
                r.put("metric", "volume");
            }
            r.putIfAbsent("threshold_volume", 9000);
            r.putIfAbsent("threshold_amount", 1e6);
            if (r.get("basic_filter") == null) {
                r.put("basic_filter", new LinkedHashMap<>(VD_BASIC_FILTER_DEFAULTS));
            } else if (r.get("basic_filter") instanceof Map<?, ?> existing) {
                Map<String, Object> merged = new LinkedHashMap<>(VD_BASIC_FILTER_DEFAULTS);
                existing.forEach((k, v) -> merged.put(String.valueOf(k), v));
                r.put("basic_filter", merged);
            }
            // 非 Map 原样保留 → validate fail-closed（不静默替换成默认值）
        }
        if ("sector".equals(type)) {
            r.put("scope", "all");
            r.put("symbols", new ArrayList<>());
            r.put("group_id", null);
        }
        // date 专属默认: 纯日历窗口, 无行情条件, 每天至多一次
        if ("date".equals(type)) {
            r.put("conditions", new ArrayList<>());
            r.putIfAbsent("remind_date", null);
            // 数值原形保留（积分性/非负由 validate fail-closed），缺省补 0
            if (!(r.get("lead_days") instanceof Number)) {
                r.put("lead_days", 0);
            }
            r.put("cooldown_seconds", 86400);
        }
        r.putIfAbsent("abnormal_window", "any");
        r.putIfAbsent("logic", "and");
        r.putIfAbsent("cooldown_seconds", 3600);
        r.putIfAbsent("severity", "info");
        r.putIfAbsent("message", "");
        r.putIfAbsent("webhook_url", "");
        r.putIfAbsent("webhook_enabled", false);
        // webhook_channels: 命中时推送的外部渠道。向后兼容: 老规则只有 webhook_enabled
        // 布尔（当时勾选即飞书+企微双推），迁移为 ['feishu','wecom'] 还原当时行为
        if (r.get("webhook_channels") == null) {
            r.put("webhook_channels", Boolean.TRUE.equals(r.get("webhook_enabled"))
                    ? new ArrayList<>(List.of("feishu", "wecom")) : new ArrayList<>());
        } else {
            List<String> kept = new ArrayList<>();
            for (String channel : stringList(r.get("webhook_channels"))) {
                if (WEBHOOK_CHANNELS.contains(channel) && !kept.contains(channel)) {
                    kept.add(channel);
                }
            }
            r.put("webhook_channels", kept);
        }
        return r;
    }

    // ─────────────────────────────────────────────── validate（fail-closed 400）

    /** 校验一条<b>已 normalize</b> 的规则，非法抛 BizException（MONITOR-001 系，缺省 400）。 */
    public static void validate(Map<String, Object> rule) {
        if (!(rule.get("name") instanceof String)) {
            throw MonitorErrors.mustBeString("name");
        }
        if (strictText(rule.get("name")).isEmpty()) {
            throw MonitorErrors.nameInvalid();   // TSP: 规则 name 不能为空
        }
        if (((String) rule.get("name")).length() > MAX_NAME_LENGTH) {
            throw MonitorErrors.textTooLong("name", MAX_NAME_LENGTH);
        }
        String type = strictText(rule.get("type"));
        if (!MonitorErrors.RuleVocabulary.RULE_TYPES.contains(type)) {
            throw MonitorErrors.typeInvalid(rule.get("type"));
        }
        Object assetType = rule.get("asset_type");
        if (assetType != null && !ASSET_TYPES.contains(strictText(assetType))) {
            throw MonitorErrors.assetTypeInvalid(assetType);
        }
        if (!(rule.get("message") instanceof String message)
                || message.length() > MAX_MESSAGE_LENGTH) {
            throw MonitorErrors.textTooLong("message", MAX_MESSAGE_LENGTH);
        }
        validateWebhookUrl(rule.get("webhook_url"));
        validateWebhookChannels(rule.get("webhook_channels"));
        switch (type) {
            case "strategy" -> validateStrategy(rule);
            case "ladder" -> validateLadder(rule);
            case "sector" -> validateSector(rule);
            case "abnormal" -> validateAbnormal(rule);
            case "volume_delta" -> validateVolumeDelta(rule);
            case "date" -> validateDate(rule);
            default -> validateConditions(rule);   // signal / price / market
        }
        validateScope(rule, type);
        validateCommon(rule);
    }

    /** webhook_url：非空时须 http(s) 且限长（推送接线前的廉价护栏，防内网/伪协议）。 */
    private static void validateWebhookUrl(Object raw) {
        if (!(raw instanceof String url) || url.isEmpty()) {
            return;
        }
        if (url.length() > MAX_WEBHOOK_URL_LENGTH
                || !url.startsWith("http://") && !url.startsWith("https://")) {
            throw MonitorErrors.webhookUrlInvalid();
        }
    }

    private static void validateWebhookChannels(Object raw) {
        if (raw instanceof List<?> channels) {
            for (Object channel : channels) {
                if (!WEBHOOK_CHANNELS.contains(strictText(channel))) {
                    throw MonitorErrors.notifyEventInvalid(channel);
                }
            }
        }
    }

    /** 策略类型: 需要 strategy_id + direction，conditions 可空（TSP 同语义）。 */
    private static void validateStrategy(Map<String, Object> rule) {
        if (strictText(rule.get("strategy_id")).isEmpty()) {
            throw MonitorErrors.strategyIdRequired();
        }
        if (!STRATEGY_DIRECTIONS.contains(strictText(rule.get("direction")))) {
            throw MonitorErrors.directionInvalid(rule.get("direction"));
        }
        if (!(rule.get("notify_events") instanceof List<?> events) || events.isEmpty()) {
            throw MonitorErrors.strategyFieldInvalid("策略类型规则至少选择一个通知事件");
        }
        for (Object event : events) {
            if (!STRATEGY_NOTIFY_EVENTS.contains(strictText(event))) {
                throw MonitorErrors.notifyEventInvalid(event);
            }
        }
        Double scoreMin = scoreBound(rule, "score_min");
        Double scoreMax = scoreBound(rule, "score_max");
        if (scoreMin != null && scoreMax != null && scoreMin > scoreMax) {
            throw MonitorErrors.scoreRangeInvalid("评分下限不能大于评分上限");
        }
    }

    /** 评分上下限：出现即须数字且在 0-100（字符串/布尔曾静默放行，已 fail-closed）。 */
    private static Double scoreBound(Map<String, Object> rule, String field) {
        Object raw = rule.get(field);
        if (raw == null) {
            return null;
        }
        Double value = number(raw);
        if (value == null || value < 0 || value > 100) {
            throw MonitorErrors.scoreRangeInvalid(
                    field + " 必须是 0 到 100 之间的数字");
        }
        return value;
    }

    /** 连板梯队封单监控: metric + threshold + direction(up/down)，不用 conditions。 */
    private static void validateLadder(Map<String, Object> rule) {
        if (!LADDER_METRICS.contains(strictText(rule.get("metric")))) {
            throw MonitorErrors.ladderFieldInvalid(
                    "metric 必须是 " + LADDER_METRICS + " 之一: " + esc(rule.get("metric")));
        }
        if (!UP_DOWN_DIRECTIONS.contains(strictText(rule.get("direction")))) {
            throw MonitorErrors.ladderFieldInvalid(
                    "direction 必须是 " + UP_DOWN_DIRECTIONS
                            + " 之一 (up=涨停炸板, down=跌停翘板): " + esc(rule.get("direction")));
        }
        Double threshold = number(rule.get("threshold"));
        if (threshold == null || threshold < 0) {
            throw MonitorErrors.ladderFieldInvalid("threshold 必须是非负数字 (封单 ≤ 此值时报警)");
        }
    }

    /** 板块监控: kind/targets/trigger/direction/threshold_pct（数据面缺口走 runtime_warning 不拒收）。 */
    private static void validateSector(Map<String, Object> rule) {
        String kind = strictText(rule.get("sector_kind"));
        if (!SECTOR_KINDS.contains(kind)) {
            throw MonitorErrors.sectorFieldInvalid(
                    "sector_kind 必须是 " + SECTOR_KINDS + " 之一: " + esc(rule.get("sector_kind")));
        }
        if (!(rule.get("sector_targets") instanceof List<?> targets) || targets.isEmpty()) {
            throw MonitorErrors.sectorFieldInvalid("板块监控至少选择一个监控对象");
        }
        if (targets.size() > 20) {
            throw MonitorErrors.sectorFieldInvalid("板块监控对象最多 20 个");
        }
        for (Object item : targets) {
            if (!(item instanceof Map<?, ?> target)
                    || strictText(target.get("key")).isEmpty()
                    || strictText(target.get("name")).isEmpty()) {
                throw MonitorErrors.sectorFieldInvalid("板块监控对象格式错误");
            }
            if (!kind.equals(strictText(target.get("kind")))) {
                throw MonitorErrors.sectorFieldInvalid("板块监控对象类型必须一致");
            }
        }
        if (!SECTOR_TRIGGERS.contains(strictText(rule.get("sector_trigger")))) {
            throw MonitorErrors.sectorFieldInvalid(
                    "sector_trigger 必须是 " + SECTOR_TRIGGERS + " 之一: " + esc(rule.get("sector_trigger")));
        }
        if (!UP_DOWN_DIRECTIONS.contains(strictText(rule.get("direction")))) {
            throw MonitorErrors.sectorFieldInvalid(
                    "板块监控 direction 必须是 up 或 down: " + esc(rule.get("direction")));
        }
        Double thresholdPct = number(rule.get("threshold_pct"));
        if (thresholdPct == null || thresholdPct <= 0 || thresholdPct > 20) {
            throw MonitorErrors.sectorFieldInvalid("板块监控阈值必须大于 0 且不超过 20%");
        }
        if ("momentum".equals(strictText(rule.get("sector_trigger")))) {
            Integer window = intOrNull(rule.get("window_minutes"));
            if (window == null || !SECTOR_WINDOWS.contains(window)) {
                throw MonitorErrors.sectorFieldInvalid(
                        "板块异动窗口必须是 " + SECTOR_WINDOWS + " 分钟之一");
            }
        }
    }

    /** 异动边缘监控: threshold_pct = 接近度阈值%（|偏离值|/规则阈值），不用 conditions。 */
    private static void validateAbnormal(Map<String, Object> rule) {
        if (!ABNORMAL_DIRECTIONS.contains(strictText(rule.get("direction")))) {
            throw MonitorErrors.abnormalFieldInvalid(
                    "异动监控 direction 必须是 " + ABNORMAL_DIRECTIONS + " 之一: " + esc(rule.get("direction")));
        }
        if (!ABNORMAL_WINDOWS.contains(strictText(rule.get("abnormal_window")))) {
            throw MonitorErrors.abnormalFieldInvalid(
                    "异动监控窗口必须是 " + ABNORMAL_WINDOWS + " 之一: " + esc(rule.get("abnormal_window")));
        }
        Double thresholdPct = number(rule.get("threshold_pct"));
        if (thresholdPct == null || thresholdPct < 1 || thresholdPct > 150) {
            throw MonitorErrors.abnormalFieldInvalid("异动接近度阈值必须是 1 到 150 之间的百分比数字");
        }
    }

    /** 轮询放量监控: 相邻两次全市场快照的成交量/成交额差值，不用 conditions。 */
    private static void validateVolumeDelta(Map<String, Object> rule) {
        String metric = strictText(rule.get("metric"));
        if (!VD_METRICS.contains(metric)) {
            throw MonitorErrors.volumeDeltaFieldInvalid(
                    "metric 必须是 " + VD_METRICS + " 之一 (volume=手数, amount=金额): " + esc(metric));
        }
        // 窗口白名单（审查收口）：非法值引擎侧静默回退 5 分钟，保存面即 400 不存废规则
        Integer window = intOrNull(rule.get("window_minutes"));
        if (!VolumeDeltaWindows.WINDOW_MINUTES.contains(window)) {
            throw MonitorErrors.volumeDeltaFieldInvalid(
                    "window_minutes 必须是 " + VolumeDeltaWindows.WINDOW_MINUTES + " 之一: "
                            + esc(rule.get("window_minutes")));
        }
        String label = "amount".equals(metric) ? "threshold_amount" : "threshold_volume";
        Double threshold = number(rule.get(label));
        if (threshold == null || threshold < 1) {
            throw MonitorErrors.volumeDeltaFieldInvalid(
                    label + " 必须是 >=1 的数字 (单轮" + ("amount".equals(metric) ? "成交额" : "成交量")
                            + "增量, 单位" + ("amount".equals(metric) ? "元" : "手") + ")");
        }
        if (rule.get("basic_filter") != null && !(rule.get("basic_filter") instanceof Map<?, ?>)) {
            throw MonitorErrors.mustBeObject("basic_filter");
        }
        if (rule.get("basic_filter") instanceof Map<?, ?> filter) {
            for (Map.Entry<?, ?> entry : filter.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (!VD_BASIC_FILTER_KEYS.contains(key)) {
                    throw MonitorErrors.volumeDeltaFieldInvalid("basic_filter 不支持字段: " + esc(key));
                }
                Object value = entry.getValue();
                if ("exclude_st".equals(key)) {
                    if (!(value instanceof Boolean)) {
                        throw MonitorErrors.volumeDeltaFieldInvalid("basic_filter.exclude_st 必须是布尔值");
                    }
                } else if (value != null) {
                    Double num = number(value);
                    if (num == null || num <= 0) {
                        throw MonitorErrors.volumeDeltaFieldInvalid(
                                "basic_filter." + esc(key) + " 必须是正数字或 null");
                    }
                }
            }
        }
    }

    /** 日期提醒: 纯日历，锚定标的（scope=symbols）避免无对象的空提醒。 */
    private static void validateDate(Map<String, Object> rule) {
        String remind = strictText(rule.get("remind_date"));
        if (remind.isEmpty()) {
            throw MonitorErrors.dateFieldInvalid("日期提醒规则必须指定 remind_date");
        }
        try {
            LocalDate.parse(remind);
        } catch (DateTimeParseException e) {
            throw MonitorErrors.dateFieldInvalid(
                    "remind_date 必须是 YYYY-MM-DD 日期: " + esc(rule.get("remind_date")));
        }
        Object lead = rule.get("lead_days");
        if (!(lead == null || lead instanceof Number)) {
            throw MonitorErrors.dateFieldInvalid("lead_days 必须是非负整数 (提前提醒天数)");
        }
        if (lead instanceof Number n && (n.intValue() != n.doubleValue() || n.intValue() < 0)) {
            throw MonitorErrors.dateFieldInvalid("lead_days 必须是非负整数 (提前提醒天数)");
        }
        if (rule.get("conditions") instanceof List<?> conds && !conds.isEmpty()) {
            throw MonitorErrors.dateFieldInvalid("日期提醒规则不支持行情 conditions");
        }
    }

    /** 信号/价格/市场类型: 需要非空 conditions（TSP 同语义，含字段白名单）。 */
    private static void validateConditions(Map<String, Object> rule) {
        if (!(rule.get("conditions") instanceof List<?> conds) || conds.isEmpty()) {
            throw MonitorErrors.conditionsEmpty();
        }
        if (conds.size() > MonitorErrors.RuleVocabulary.MAX_CONDITIONS) {
            throw MonitorErrors.conditionsTooMany(conds.size());
        }
        for (int i = 0; i < conds.size(); i++) {
            Object item = conds.get(i);
            if (!(item instanceof Map<?, ?> cond)) {
                throw MonitorErrors.conditionMalformed(i, "格式错误");
            }
            String field = strictText(cond.get("field"));
            if (field.isEmpty()) {
                throw MonitorErrors.conditionMalformed(i, "field 不能为空");
            }
            String op = strictText(cond.get("op"));
            // market_* 市场级列与个股行字段分面（审查收口）：跨类型引用会「保存成功
            // 但条件恒 false 且无任何 warning」——保存面直接 400，不存废规则。
            // market 类型放行组合：market_* 阈值列（市场行求值）+ 信号列 truth
            // （市场行无信号列求值面，runtimeWarning 已声明，seed 演示规则同款）
            boolean marketColumn = field.startsWith("market_");
            boolean signalTruth = op.equals("truth") && MonitorRuleFields.isSignalField(field);
            if ("market".equals(String.valueOf(rule.get("type")))) {
                if (!marketColumn && !signalTruth) {
                    throw MonitorErrors.conditionMalformed(i,
                            "market 类型条件仅支持 market_* 市场级指标列 (或信号列 truth): "
                                    + esc(field));
                }
            } else if (marketColumn && !op.equals("truth")) {
                throw MonitorErrors.conditionMalformed(i,
                        "market_* 市场级指标列仅 market 类型规则可引用: " + esc(field));
            }
            switch (op) {
                case "truth" -> {
                    // 布尔信号: field 必须是 signal_/csg_ 前缀
                    if (!MonitorRuleFields.isSignalField(field)) {
                        throw MonitorErrors.conditionMalformed(i,
                                "op=truth 时 field 必须是信号列 (signal_/csg_ 前缀): " + esc(field));
                    }
                }
                case ">", ">=", "<", "<=", "==", "!=" -> {
                    // 阈值比较: field 必须在白名单, 需要 value
                    if (!MonitorRuleFields.isThresholdField(field)) {
                        throw MonitorErrors.conditionMalformed(i,
                                "阈值字段 " + esc(field) + " 不在本仓数据面白名单 (见 GET /options threshold_fields)");
                    }
                    if (number(cond.get("value")) == null) {
                        throw MonitorErrors.conditionMalformed(i, "value 必须是数字");
                    }
                }
                default -> throw MonitorErrors.conditionMalformed(
                        i, "op " + esc(op) + " 非法 (应为 truth 或 " + THRESHOLD_OPS + ")");
            }
        }
    }

    private static void validateScope(Map<String, Object> rule, String type) {
        String scope = strictText(rule.get("scope"));
        if (!MonitorErrors.RuleVocabulary.SCOPES.contains(scope)) {
            throw MonitorErrors.scopeInvalid(rule.get("scope"));
        }
        if ("symbols".equals(scope)) {
            Object raw = rule.get("symbols");
            if (!(raw instanceof List<?> symbols) || symbols.isEmpty()) {
                throw MonitorErrors.symbolsRequired();
            }
            for (Object item : symbols) {
                if (!(item instanceof String s) || s.isBlank()) {
                    throw MonitorErrors.symbolEntryInvalid();
                }
            }
            if (symbols.size() > MAX_SYMBOLS) {
                throw MonitorErrors.symbolsTooMany(symbols.size());
            }
        }
        if ("watchlist_group".equals(scope) && strictText(rule.get("group_id")).isEmpty()) {
            throw MonitorErrors.groupRequired();
        }
        // asset_type 组合约束（TSP validate 镜像）：index 限 signal/price + symbols
        // 作用域；watchlist_group 作用域仅 stock
        String assetType = strictText(rule.get("asset_type"));
        if ("index".equals(assetType) && (!INDEX_TYPES.contains(type)
                || !"symbols".equals(scope))) {
            throw MonitorErrors.assetTypeCombinationInvalid(
                    "asset_type=index 仅支持 signal/price 类型的指定标的监控");
        }
        if ("watchlist_group".equals(scope) && !assetType.isEmpty()
                && !"stock".equals(assetType)) {
            throw MonitorErrors.assetTypeCombinationInvalid(
                    "自选分组监控仅支持 asset_type=stock");
        }
        // 分时穿越信号仅支持指定标的（TSP uses_intraday_signals 约束）
        if (usesIntradaySignals(rule) && !"symbols".equals(scope)) {
            throw MonitorErrors.intradaySymbolsOnly();
        }
        if ("volume_delta".equals(type) && "sector".equals(scope)) {
            throw MonitorErrors.volumeDeltaFieldInvalid("轮询放量监控不支持板块作用域");
        }
    }

    private static void validateCommon(Map<String, Object> rule) {
        Object enabled = rule.get("enabled");
        if (!(enabled instanceof Boolean)) {
            throw MonitorErrors.enabledInvalid(enabled);
        }
        if (!MonitorErrors.RuleVocabulary.SEVERITIES.contains(strictText(rule.get("severity")))) {
            throw MonitorErrors.severityInvalid(rule.get("severity"));
        }
        Object cooldown = rule.get("cooldown_seconds");
        if (!(cooldown instanceof Number n) || n.intValue() != n.doubleValue() || n.intValue() < 0) {
            throw MonitorErrors.cooldownInvalid(cooldown);
        }
        if (!MonitorErrors.RuleVocabulary.LOGICS.contains(strictText(rule.get("logic")))) {
            throw MonitorErrors.logicInvalid(rule.get("logic"));
        }
    }

    // ─────────────────────────────────────────── runtimeWarning（数据面声明）

    /**
     * 本仓数据面无法评估的声明（保存/读取均返回，文案稳定可断言）。
     * 触发面（按优先级，单字段取首条）：
     * <ol>
     *   <li>{@code type=sector} 或 {@code scope=sector}——THS 板块目录/成分数据面未接入
     *       （spec Out of Scope，规则可存、评估降级）；</li>
     *   <li>conditions 含分时穿越信号列（{@code op=truth} 且 field ∈
     *       {@code INTRADAY_SIGNAL_FIELDS}）——分时频率布尔列仍未物化；</li>
     *   <li>{@code type=market} 含 truth 信号列——市场行无 per-symbol 求值窗口，
     *       信号列 truth 在市场规则上不可求值（checkpoint §二十一接线仅覆盖
     *       price/signal 类型的个股行规则）。</li>
     * </ol>
     * fuyao 官方池面（ladder）、enriched 日频面（price/market 阈值条件）、策略面
     * （type=strategy）、日历（type=date）、盘快照差分面（volume_delta，票 M3-06
     * 引擎接入评估——票03 时代的「不会评估触发」warning 随之撤销）、异动面
     * （abnormal，票 M3-06）、日频信号列（signal_/csg_ truth 于 price/signal
     * 规则，checkpoint §二十一：builtin registry / 用户信号库声明式求值）
     * 均已接线 → 不声明。未知信号 id 求值期 fail-closed 判 false（不属保存面声明）。
     * 动态告警（scope=watchlist_group 绑定分组被删、market 产物未落盘）由 app 层
     * 读取时附加，优先于本函数。
     */
    public static Optional<String> runtimeWarning(Map<String, Object> rule) {
        String type = strictText(rule.get("type"));
        if ("sector".equals(type) || "sector".equals(strictText(rule.get("scope")))) {
            return Optional.of("板块数据面未接入 (THS 板块目录/成分未同步), 规则已保存但当前不会评估触发");
        }
        if (rule.get("conditions") instanceof List<?> conds) {
            boolean market = "market".equals(type);
            for (Object item : conds) {
                if (!(item instanceof Map<?, ?> cond)
                        || !"truth".equals(strictText(cond.get("op")))) {
                    continue;
                }
                String field = strictText(cond.get("field"));
                if (MonitorRuleFields.INTRADAY_SIGNAL_FIELDS.contains(field)) {
                    return Optional.of("分时信号列数据面未接入, op=truth 条件当前不会满足");
                }
                if (market && MonitorRuleFields.isSignalField(field)) {
                    return Optional.of("市场行无信号列求值面 (market 类型 truth 条件当前不会满足)");
                }
            }
        }
        return Optional.empty();
    }

    /** 是否引用分时穿越信号（TSP uses_intraday_signals 同语义）。 */
    public static boolean usesIntradaySignals(Map<String, Object> rule) {
        if (!(rule.get("conditions") instanceof List<?> conds)) {
            return false;
        }
        for (Object item : conds) {
            if (item instanceof Map<?, ?> cond
                    && "truth".equals(strictText(cond.get("op")))
                    && MonitorRuleFields.INTRADAY_SIGNAL_FIELDS.contains(strictText(cond.get("field")))) {
                return true;
            }
        }
        return false;
    }

    // ───────────────────────────────────────────────────────────── 辅助

    /** 词表/身份字段统一：trim 保留大小写（TSP 枚举为精确匹配，fail-closed）。 */
    private static String strictText(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(item == null ? "" : String.valueOf(item));
        }
        return out;
    }

    /** 数值解析：Number → double（NaN/Inf → null），否则 null（JSON 反序列化产出 Integer/Long/Double）。 */
    private static Double number(Object raw) {
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            return Double.isFinite(v) ? v : null;
        }
        return null;
    }

    private static Integer intOrNull(Object raw) {
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            if (v == Math.rint(v) && v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
                return (int) v;
            }
        }
        return null;
    }

    /** 错误消息回显净化（WatchlistErrors.safe 同口径：受限字符 + 截断 64）。 */
    private static String esc(Object raw) {
        if (raw == null) {
            return "null";
        }
        String filtered = String.valueOf(raw).replaceAll("[^a-zA-Z0-9._\\-]", "");
        return filtered.length() <= 64 ? filtered : filtered.substring(0, 64);
    }
}
