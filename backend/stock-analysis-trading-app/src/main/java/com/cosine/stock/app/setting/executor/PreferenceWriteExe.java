package com.cosine.stock.app.setting.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * 偏好写开关（TSP {@code settings/preferences/*} PUT 族）。
 *
 * <h3>为什么分「真写」与「如实拒绝」两类</h3>
 * 上游 46 个偏好写端点，本仓原有 44 个是 404。逐个核对消费方后分成两类：
 *
 * <ul>
 *   <li><b>落库</b>：值由<b>前端</b>读回并据此改变行为——导航顺序、看板布局、
 *       列表列配置、遮罩开关、看板 SSE 刷新页等。落库后开关<b>真的生效</b>
 *       （{@code Layout.tsx} / {@code useDashboardLayout.ts} 等都直接读
 *       {@code prefs?.<key>}）。</li>
 *   <li><b>如实拒绝</b>：值要生效需要一个<b>本仓不存在的后端子系统</b>——分钟同步
 *       调度、飞书/企微/邮件投递、复盘调度、批量压缩、深度盘口轮询、限价阶梯巡检。
 *       落库会让用户看到「已开启」而实际什么也不会发生（说了做不到）。统一回
 *       400 + 具体原因，替代原来的 404 噪音。</li>
 * </ul>
 *
 * <p><b>assistant-auto-approve 归到拒绝类</b>：前端只把它渲染成开关文案
 * （{@code AssistantDrawer} 的「已开启: 助手会不经确认直接写入」），真正的免确认
 * 分支在服务端确认闸门里——本仓闸门恒开。落库会让那句文案变成假话。
 *
 * <h3>存储</h3>
 * 复用配置中心 {@code user_config_values}（复合主键 (user_id, config_key)，天然
 * 用户隔离）。值统一以 <b>JSON 文本</b>存（{@code UserConfigValueRepository.upsert}
 * 走 {@code to_jsonb(?::text)}），读回再反序列化——布尔/数字/数组/对象的类型信息
 * 都无损，不必为每个键登记 {@code config_definitions} 行。
 * 键加 {@code pref.} 前缀，避免与配置中心的既有键（如 {@code quota.*}）撞名。
 */
@Component
public class PreferenceWriteExe {

    /** 存储键前缀：区分配置中心的注册表键与「界面偏好」。 */
    static final String KEY_PREFIX = "pref.";

    /** 契约错误码：形状不合法（fail-closed，不做静默修正）。 */
    static final String BAD_SHAPE = "PREF-002";
    /** 契约错误码：本部署不支持该偏好（有明确原因，非 404 噪音）。 */
    static final String UNSUPPORTED = "PREF-501";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单条偏好定义：存储键 + 从请求体取值 + 校验。 */
    private record Spec(String configKey, Function<Map<String, Object>, Object> extract) {
    }

    /** 落库类：URL 段 → 定义。空 body 字段按缺省跳过（PATCH 语义，宽容但类型严格）。 */
    private static final Map<String, Spec> SUPPORTED = Map.ofEntries(
            Map.entry("nav-order", new Spec("nav_order",
                    body -> strList(body, "nav_order", "导航顺序"))),
            Map.entry("nav-hidden", new Spec("nav_hidden",
                    body -> strList(body, "nav_hidden", "隐藏页面"))),
            Map.entry("dashboard-layout", new Spec("dashboard_layout",
                    PreferenceWriteExe::dashboardLayout)),
            Map.entry("watchlist-columns", new Spec("watchlist_columns",
                    body -> columnList(body, "columns", "自选列配置"))),
            Map.entry("screener-result-columns", new Spec("screener_result_columns",
                    body -> columnList(body, "columns", "策略结果列配置"))),
            Map.entry("assistant-mask", new Spec("assistant_mask_enabled",
                    body -> bool(body, "enabled", "毛玻璃遮罩"))),
            Map.entry("watchlist-groups-in-nav", new Spec("watchlist_groups_in_nav",
                    body -> bool(body, "watchlist_groups_in_nav", "自选分组入导航"))),
            Map.entry("realtime-quotes", new Spec("realtime_quotes_enabled",
                    body -> bool(body, "realtime_quotes_enabled", "实时行情开关")))
    );

    /**
     * 拒绝类：URL 段 → 用户看得懂的原因。**每一条都必须点明缺的是哪个后端能力**，
     * 否则用户只看到「不支持」，不知道该找什么替代。
     */
    private static final Map<String, String> UNSUPPORTED_REASON = Map.ofEntries(
            Map.entry("minute-sync", "分钟同步调度本部署未建（app.pipeline 只管日线与盘前盘后）"),
            Map.entry("data-source-job-timeouts", "数据源任务超时由 env 固定，不支持界面覆写"),
            Map.entry("minute-batch-compress", "分钟批量传输压缩本部署未建"),
            Map.entry("daily-batch-compress", "日线批量传输压缩本部署未建"),
            Map.entry("pipeline-pull-types", "管道拉取范围由 env 固定，不支持界面覆写"),
            Map.entry("pipeline-regime-enabled", "本仓无 regime 数据面（ADR-0007），该开关无落点"),
            Map.entry("regime-batch-params", "本仓无 regime 计算面，批量参数无落点"),
            Map.entry("pipeline-index-symbols", "管道指数标的由 env 固定，不支持界面覆写"),
            Map.entry("pipeline-schedule", "盘后管道触发时刻由 env 固定（app.pipeline.*），不支持界面覆写"),
            Map.entry("instruments-schedule", "标的同步调度本部署未建"),
            Map.entry("enriched-batch-size", "增强列批量大小本部署未建"),
            Map.entry("index-daily-batch-size", "指数日线批量大小本部署未建"),
            Map.entry("daily-batch-symbols", "日线批量标的数本部署未建"),
            Map.entry("minute-batch-symbols", "分钟批量标的数本部署未建"),
            Map.entry("backtest-worker-rss-limit", "回测 worker 为进程内执行，无独立 RSS 上限"),
            Map.entry("depth-polling-interval", "深度盘口轮询本部署未建"),
            Map.entry("depth-finalize-time", "深度盘口收尾本部署未建"),
            Map.entry("limit-ladder-monitor", "限价阶梯巡检本部署未建"),
            Map.entry("review-schedule", "复盘调度本部署未建"),
            Map.entry("review-push", "复盘推送本部署未建（推送走通知渠道面 §2.11）"),
            Map.entry("feishu-webhook", "飞书投递走通知渠道面（/api/notify/channels），该偏好无落点"),
            Map.entry("wecom-webhook", "企微投递走通知渠道面（/api/notify/channels），该偏好无落点"),
            Map.entry("custom-webhook", "自定义 Webhook 投递走通知渠道面，该偏好无落点"),
            Map.entry("email-smtp", "邮件投递走通知渠道面，该偏好无落点"),
            Map.entry("wecom-bot", "企微机器人本部署未建（走通知渠道面配置群机器人）"),
            Map.entry("wecom-bot-toggle", "企微机器人本部署未建"),
            Map.entry("webhook-enabled-default", "通知默认开关走通知渠道面，该偏好无落点"),
            Map.entry("webhook-default-channels", "通知默认渠道走通知渠道面，该偏好无落点"),
            Map.entry("webhook-test", "通知测试走 /api/notify/channels/{id}/test"),
            Map.entry("limit-ladder-monitor/run", "限价阶梯巡检本部署未建"),
            Map.entry("data-providers", "数据源路由在 /api/routing（全局矩阵 + 用户偏好），该偏好无落点"),
            Map.entry("system-notify", "系统级通知本部署未建"),
            Map.entry("mainline-filter", "本仓无 regime 主线计算面（ADR-0007），该筛选无落点"),
            Map.entry("market-recap-prompt", "复盘 AI 分析本部署未建（助手工具面明确不含复盘）"),
            Map.entry("assistant-auto-approve", "助手确认闸门恒开——免确认会给写工具开一条不经确认的通道"),
            Map.entry("quote-interval", "行情轮询间隔由 env 固定（app.poll.interval-sec），不支持界面覆写"),
            Map.entry("realtime-quote-scope", "实时拉取范围由 env 固定，不支持界面覆写")
    );

    /** realtime-monitor 一次提交多个键（前端一个 save 覆盖整屏）。 */
    private static final Map<String, String> MONITOR_KEYS = Map.ofEntries(
            Map.entry("sse_refresh_pages", "OBJECT"),
            Map.entry("strategy_monitor_enabled", "BOOL"),
            Map.entry("strategy_monitor_ids", "LIST"),
            Map.entry("screener_auto_run", "BOOL"),
            Map.entry("minute_intraday_refresh", "BOOL"),
            Map.entry("minute_intraday_refresh_interval", "INT"),
            Map.entry("monitor_ext_fields", "OBJECT")
    );

    private final UserConfigValueRepository values;
    private final UserContextResolver userContext;

    public PreferenceWriteExe(UserConfigValueRepository values, UserContextResolver userContext) {
        this.values = values;
        this.userContext = userContext;
    }

    /**
     * 写一条偏好。返回响应体（形状对齐 `lib/api.ts` 各 `update*` 的 `request<T>`）。
     * 不支持 → {@link #UNSUPPORTED}；形状不合法 → {@link #BAD_SHAPE}。
     */
    public Map<String, Object> write(String slug, Map<String, Object> body) {
        if (slug == null || slug.isBlank()) {
            throw badShape("偏好名不能为空");
        }
        if (body == null) {
            body = Map.of();
        }
        if ("realtime-monitor".equals(slug)) {
            return writeMonitor(body);
        }
        String reason = UNSUPPORTED_REASON.get(slug);
        if (reason != null) {
            throw new BizException(UNSUPPORTED, reason);
        }
        Spec spec = SUPPORTED.get(slug);
        if (spec == null) {
            throw new BizException(UNSUPPORTED, "未知偏好项: " + slug);
        }
        Object value = spec.extract().apply(body);
        persist(spec.configKey(), value);
        return responseFor(slug, spec.configKey(), value);
    }

    /** 已存偏好（config_key → 值），供 GET /preferences 覆盖默认值。 */
    public Map<String, Object> stored(long userId) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String configKey : knownConfigKeys()) {
            readValue(userId, configKey).ifPresent(v -> out.put(configKey, v));
        }
        return out;
    }

    /** 单键读取（列配置端点用）。 */
    public Optional<Object> read(long userId, String configKey) {
        return readValue(userId, configKey);
    }

    private Map<String, Object> writeMonitor(Map<String, Object> body) {
        Map<String, Object> stored = new LinkedHashMap<>();
        Map<String, Object> response = new LinkedHashMap<>();
        for (var e : MONITOR_KEYS.entrySet()) {
            String key = e.getKey();
            if (!body.containsKey(key)) {
                continue;                       // 前端按需只提交改动过的键
            }
            Object value = switch (e.getValue()) {
                case "BOOL" -> asBool(body.get(key), key);
                case "INT" -> asInt(body.get(key), key);
                case "LIST" -> asList(body.get(key), key);
                default -> asObject(body.get(key), key);
            };
            persist(key, value);
            stored.put(key, value);
            response.put(key, value);
        }
        if (response.isEmpty()) {
            throw badShape("实时监控偏好至少要提交一项");
        }
        return response;
    }

    private void persist(String configKey, Object value) {
        try {
            values.upsert(userContext.currentUserId(), KEY_PREFIX + configKey,
                    JSON.writeValueAsString(value));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw badShape("偏好值无法序列化: " + configKey);
        }
    }

    private Optional<Object> readValue(long userId, String configKey) {
        return values.findValue(userId, KEY_PREFIX + configKey).flatMap(text -> {
            try {
                return Optional.ofNullable(JSON.readValue(text, new TypeReference<Object>() { }));
            } catch (Exception e) {
                // 坏值当未设置——一条读不出来的偏好不该让整个设置页打不开
                return Optional.empty();
            }
        });
    }

    private static List<String> knownConfigKeys() {
        List<String> keys = new ArrayList<>();
        SUPPORTED.values().forEach(s -> keys.add(s.configKey()));
        keys.addAll(MONITOR_KEYS.keySet());
        return keys;
    }

    private static Map<String, Object> responseFor(String slug, String configKey, Object value) {
        Map<String, Object> body = new LinkedHashMap<>();
        switch (slug) {
            case "watchlist-columns", "screener-result-columns" -> body.put("columns", value);
            case "dashboard-layout" -> body.put("dashboard_layout", value);
            case "realtime-quotes" -> {
                body.put("realtime_quotes_enabled", value);
                body.put("mode", "local");
            }
            default -> body.put(configKey, value);
        }
        return body;
    }

    // ── 取值 + fail-closed 校验 ──────────────────────────────────────────

    private static Object dashboardLayout(Map<String, Object> body) {
        if (!body.containsKey("layout")) {
            if (body.containsKey("dashboard_layout")) {
                return body.get("dashboard_layout");    // null = 恢复默认布局
            }
            throw badShape("缺少 layout 字段");
        }
        Object layout = body.get("layout");
        if (layout != null && !(layout instanceof Map)) {
            throw badShape("layout 必须是对象或 null");
        }
        return layout;
    }

    private static Object columnList(Map<String, Object> body, String field, String label) {
        Object raw = body.get(field);
        if (raw == null) {
            throw badShape(label + " 必填");
        }
        if (!(raw instanceof List<?>)) {
            throw badShape(label + " 必须是数组");
        }
        return raw;
    }

    private static List<String> strList(Map<String, Object> body, String field, String label) {
        return asList(body.get(field), label).stream().map(String::valueOf).toList();
    }

    private static boolean bool(Map<String, Object> body, String field, String label) {
        return asBool(body.get(field), label);
    }

    private static boolean asBool(Object raw, String label) {
        if (raw instanceof Boolean b) {
            return b;
        }
        throw badShape(label + " 必须是布尔值");
    }

    private static int asInt(Object raw, String label) {
        if (raw instanceof Number n) {
            return n.intValue();
        }
        throw badShape(label + " 必须是整数");
    }

    private static List<?> asList(Object raw, String label) {
        if (raw instanceof List<?> list) {
            return list;
        }
        throw badShape(label + " 必须是数组");
    }

    private static Object asObject(Object raw, String label) {
        if (raw instanceof Map) {
            return raw;
        }
        throw badShape(label + " 必须是对象");
    }

    static BizException badShape(String message) {
        return new BizException(BAD_SHAPE, message);
    }
}
