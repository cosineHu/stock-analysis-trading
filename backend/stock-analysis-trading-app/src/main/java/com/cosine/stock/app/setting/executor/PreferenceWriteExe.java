package com.cosine.stock.app.setting.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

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

    private static final Logger log = LoggerFactory.getLogger(PreferenceWriteExe.class);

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
                    body -> bool(body, "realtime_quotes_enabled", "实时行情开关"))),
            // M11-P0.5：regime 管道开关落点（原拒绝类迁移——regime 数据面已 Java
            // 主干轨落地：RegimeBuilderExe + /api/regime/*，上游 pipeline_regime_enabled
            // 开关语义对齐：默认关，开后盘后管道尾部增量补算）
            Map.entry("pipeline-regime-enabled", new Spec("pipeline_regime_enabled",
                    body -> bool(body, "pipeline_regime_enabled", "regime 管道开关")))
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

    // ── nav-layout（上游 nav_layout.validate_nav_layout 对偶）──────────────

    private static final Pattern NAV_GROUP_ID = Pattern.compile("group:[a-zA-Z0-9_-]{1,64}");
    private static final int NAV_MAX_ITEMS = 500;
    private static final int NAV_MAX_BYTES = 64 * 1024;
    private static final int NAV_MAX_PATH = 256;
    private static final int NAV_MAX_LABEL = 32;

    // ── ui-prefs（上游 preferences._UI_PREFS_KEYS 对偶）───────────────────

    /**
     * 白名单 17 键：通知弹窗/声效/语音播报/外链模板/界面缩放 + 局部界面状态
     * （监控徽标/设置页收起/回测列表高度/导航形态）+ 助手悬浮球 + 策略池影子 + 主题。
     * 前端 {@code lib/uiPrefs.ts} 的 SPECS 与此一一对应——这里只拦「写任意结构」，
     * 新增键前后端各加一行即可。
     */
    private static final Set<String> UI_PREFS_KEYS = Set.of(
            "alert_toast_enabled", "alert_toast_max", "alert_sound_enabled", "alert_sound",
            "voice_broadcast_enabled", "voice_broadcast_voice", "voice_broadcast_rate",
            "stock_external_template", "page_zoom", "monitor_badge_enabled",
            "settings_nav_collapsed", "bt_strategy_list_maxh", "nav_state", "nav_groups",
            "assistant_fab_enabled", "strategy_pool", "theme");

    /** 上游 _UI_PREFS_MAX_JSON：整个 blob 上限。 */
    static final int UI_PREFS_MAX_BYTES = 16 * 1024;

    private final UserConfigValueRepository values;
    private final UserContextResolver userContext;
    /** M155：竞价评估窗偏好（SYSTEM 层三键，委托读写）。 */
    private final AuctionWindowPrefExe auctionWindowPref;

    public PreferenceWriteExe(UserConfigValueRepository values, UserContextResolver userContext,
                              AuctionWindowPrefExe auctionWindowPref) {
        this.values = values;
        this.userContext = userContext;
        this.auctionWindowPref = auctionWindowPref;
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
        if ("nav-layout".equals(slug)) {
            return writeNavLayout(body);
        }
        if ("ui-prefs".equals(slug)) {
            return writeUiPrefs(body);
        }
        if ("regime-batch-params".equals(slug)) {
            return writeRegimeBatch(body);
        }
        if ("auction-strategy-window".equals(slug)) {
            // M155：SYSTEM 层三键（非用户偏好），委托 AuctionWindowPrefExe
            return auctionWindowPref.update(body);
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

    /**
     * PUT nav-layout（上游 {@code set_nav_layout} 对偶）：布局 + 派生平铺顺序 +
     * 可选隐藏项，<b>同一次保存原子更新</b>——归属和顺序不允许出现半截状态。
     *
     * <p>{@code nav_layout=null} = 解散全部分类回到旧版平铺（此时<b>不</b>改
     * nav_order，旧顺序原样保留作回退）；非 null 时派生 {@code nav_order}
     * 平铺副本，供旧版本前端回退读取。
     */
    private Map<String, Object> writeNavLayout(Map<String, Object> body) {
        if (!body.containsKey("nav_layout")) {
            throw badShape("缺少 nav_layout 字段");
        }
        Object raw = body.get("nav_layout");
        Map<String, Object> layout = null;
        if (raw != null) {
            if (!(raw instanceof Map)) {
                throw badShape("nav_layout 必须是对象或 null");
            }
            layout = validateNavLayout(raw);
        }
        // 盘上已有更高版本的布局时拒绝覆盖（上游同语义）
        readValue(userContext.currentUserId(), "nav_layout").ifPresent(stored -> {
            if (stored instanceof Map<?, ?> m && m.get("v") instanceof Number v && v.intValue() != 1) {
                throw badShape("导航布局由更高版本创建，请升级后再修改");
            }
        });
        persist("nav_layout", layout);
        List<String> flat = null;
        if (layout != null) {
            flat = flatNavOrder(layout);
            persist("nav_order", flat);
        }
        List<String> hidden = null;
        if (body.get("nav_hidden") != null) {
            hidden = strList(body, "nav_hidden", "隐藏页面").stream()
                    .filter(x -> !"/".equals(x))
                    .distinct()
                    .toList();
            persist("nav_hidden", hidden);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("nav_layout", layout);
        response.put("nav_order", flat != null ? flat
                : readValue(userContext.currentUserId(), "nav_order").orElse(List.of()));
        response.put("nav_hidden", hidden != null ? hidden
                : readValue(userContext.currentUserId(), "nav_hidden").orElse(List.of()));
        return response;
    }

    /** 校验并清洗导航布局（上游 {@code validate_nav_layout} 逐条对偶，fail-closed）。 */
    private static Map<String, Object> validateNavLayout(Object raw) {
        if (!(raw instanceof Map<?, ?> root)) {
            throw badShape("导航布局须为对象");
        }
        if (!(root.get("v") instanceof Integer v) || v != 1) {
            throw badShape("不支持的导航布局版本");
        }
        if (!(root.get("items") instanceof List<?> items)) {
            throw badShape("导航布局 items 须为列表");
        }
        if (items.size() > NAV_MAX_ITEMS) {
            throw badShape("导航布局 items 最多 " + NAV_MAX_ITEMS + " 项");
        }
        try {
            if (JSON.writeValueAsString(root).length() > NAV_MAX_BYTES) {
                throw badShape("导航布局不能超过 64KB");
            }
        } catch (JsonProcessingException e) {
            throw badShape("导航布局无法序列化");
        }
        Set<String> pages = new HashSet<>();
        Set<String> groups = new HashSet<>();
        List<Object> cleaned = new ArrayList<>();
        for (Object item : items) {
            if (item instanceof Map<?, ?> m && "group".equals(m.get("type"))) {
                cleaned.add(validateNavGroup(m, pages, groups));
            } else {
                cleaned.add(validateNavPage(item, pages, false));
            }
        }
        // 看板固定在顶层第一位（导入旧数据或客户端省略时也保留固定入口）
        List<Object> outItems = new ArrayList<>();
        outItems.add(Map.of("type", "page", "id", "/"));
        for (Object item : cleaned) {
            if (item instanceof Map<?, ?> m && !"/".equals(m.get("id"))) {
                outItems.add(item);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("v", 1);
        out.put("items", outItems);
        return out;
    }

    /** 页面节点：id 须为站内路径，全树唯一；分类子页不得是看板「/」。 */
    private static Map<String, Object> validateNavPage(Object raw, Set<String> pages, boolean child) {
        if (!(raw instanceof Map<?, ?> m) || !"page".equals(m.get("type"))) {
            throw badShape("分类下面只能放页面，不支持嵌套分类");
        }
        if (!(m.get("id") instanceof String path)
                || !path.startsWith("/") || path.startsWith("//")
                || path.length() > NAV_MAX_PATH
                || path.indexOf('?') >= 0 || path.indexOf('#') >= 0 || path.indexOf('\\') >= 0
                || path.chars().anyMatch(c -> c < 32)) {
            throw badShape("菜单 ID 须为站内页面路径");
        }
        if (!pages.add(path)) {
            throw badShape("同一页面只能出现一次");
        }
        if (child && "/".equals(path)) {
            throw badShape("看板固定在顶层，不能移入分类");
        }
        return Map.of("type", "page", "id", path);
    }

    /** 分类节点：id 形如 group:xxx，名称 1~32 字，children 只能装页面。 */
    private static Map<String, Object> validateNavGroup(Map<?, ?> raw, Set<String> pages, Set<String> groups) {
        if (!(raw.get("id") instanceof String gid) || !NAV_GROUP_ID.matcher(gid).matches()) {
            throw badShape("分类 ID 无效");
        }
        if (!groups.add(gid)) {
            throw badShape("分类 ID 不能重复");
        }
        String label = raw.get("label") instanceof String s ? s.strip() : "";
        if (label.isEmpty() || label.length() > NAV_MAX_LABEL) {
            throw badShape("分类名称须为 1~" + NAV_MAX_LABEL + " 个字符");
        }
        if (!(raw.get("children") instanceof List<?> children) || children.size() > NAV_MAX_ITEMS) {
            throw badShape("分类 children 须为列表，最多 " + NAV_MAX_ITEMS + " 项");
        }
        List<Object> kids = new ArrayList<>();
        for (Object child : children) {
            kids.add(validateNavPage(child, pages, true));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "group");
        out.put("id", gid);
        out.put("label", label);
        out.put("children", kids);
        return out;
    }

    /** 布局 → 平铺页面顺序（分类原地展平；上游 flat_nav_order 对偶）。 */
    private static List<String> flatNavOrder(Map<String, Object> layout) {
        List<String> out = new ArrayList<>();
        for (Object item : (List<?>) layout.get("items")) {
            if (item instanceof Map<?, ?> m && "group".equals(m.get("type"))) {
                for (Object child : (List<?>) m.get("children")) {
                    if (child instanceof Map<?, ?> c && c.get("id") instanceof String id) {
                        out.add(id);
                    }
                }
            } else if (item instanceof Map<?, ?> m && m.get("id") instanceof String id) {
                out.add(id);
            }
        }
        return out;
    }

    /**
     * PUT ui-prefs（上游 {@code set_ui_prefs} 对偶）：合并保存界面偏好的后端权威副本。
     * 白名单外键忽略；值只收标量；null = 删除该项（回前端默认）；整个 blob ≤16KB。
     */
    /**
     * M11-P0.5：regime 批量参数（上游 {@code updateRegimeBatchParams} 对偶）。
     * body {@code {batch_days?, warmup_days?}} 双键均可选（PATCH 语义）；键全缺
     * → 报形状错。batch_days = 盘后管道 regime 增量窗口（交易日窗口按日历日近似，
     * 幂等重算安全）；warmup_days 契约在位但计算面预热固定 20 交易日
     * （RegimeBuilderExe#WARMUP_DAYS），落库不接线——如实标注而非假生效。
     */
    private Map<String, Object> writeRegimeBatch(Map<String, Object> body) {
        boolean hasBatch = body.containsKey("batch_days");
        boolean hasWarmup = body.containsKey("warmup_days");
        if (!hasBatch && !hasWarmup) {
            throw badShape("regime 批量参数至少提交一项（batch_days / warmup_days）");
        }
        Map<String, Object> response = new LinkedHashMap<>();
        if (hasBatch) {
            int batchDays = asInt(body.get("batch_days"), "batch_days");
            if (batchDays < 1 || batchDays > 365) {
                throw badShape("batch_days 须在 1..365: " + batchDays);
            }
            persist("regime_batch_days", batchDays);
            response.put("regime_batch_days", batchDays);
        }
        if (hasWarmup) {
            int warmupDays = asInt(body.get("warmup_days"), "warmup_days");
            if (warmupDays < 0 || warmupDays > 365) {
                throw badShape("warmup_days 须在 0..365: " + warmupDays);
            }
            persist("regime_warmup_days", warmupDays);
            response.put("regime_warmup_days", warmupDays);
        }
        return response;
    }

    private Map<String, Object> writeUiPrefs(Map<String, Object> body) {
        Map<String, Object> current = new LinkedHashMap<>();
        readValue(userContext.currentUserId(), "ui_prefs").ifPresent(stored -> {
            if (stored instanceof Map<?, ?> m) {
                m.forEach((k, v) -> current.put(String.valueOf(k), v));
            }
        });
        for (var e : body.entrySet()) {
            String key = e.getKey();
            if (!UI_PREFS_KEYS.contains(key)) {
                continue;                       // 未知键忽略（上游同语义）
            }
            Object value = e.getValue();
            if ("theme".equals(key) && value != null
                    && !"light".equals(value) && !"dark".equals(value)) {
                throw badShape("ui_prefs.theme 仅接受 light / dark");
            }
            if ("strategy_pool".equals(key) && value != null) {
                if (!(value instanceof String text)) {
                    throw badShape("ui_prefs.strategy_pool 须为策略 ID 列表的 JSON 文本");
                }
                try {
                    List<?> pool = JSON.readValue(text, new TypeReference<List<?>>() { });
                    if (pool.stream().anyMatch(x -> !(x instanceof String))) {
                        throw badShape("ui_prefs.strategy_pool 须为策略 ID 列表的 JSON 文本");
                    }
                } catch (JsonProcessingException ex) {
                    throw badShape("ui_prefs.strategy_pool 须为策略 ID 列表的 JSON 文本");
                }
            }
            if (value == null) {
                current.remove(key);            // null = 删除，回前端默认
            } else if (value instanceof Boolean || value instanceof Number || value instanceof String) {
                current.put(key, value);
            } else {
                throw badShape("ui_prefs." + key + " 只接受标量");
            }
        }
        try {
            if (JSON.writeValueAsString(current).length() > UI_PREFS_MAX_BYTES) {
                throw badShape("ui_prefs 数据过大 (>16KB)");
            }
        } catch (JsonProcessingException ex) {
            throw badShape("ui_prefs 无法序列化");
        }
        persist("ui_prefs", current);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ui_prefs", current);
        return response;
    }

    /**
     * 策略池写路径的影子维护（上游 {@code strategy_pool._write} 对偶）：池每次落库
     * 同步 {@code ui_prefs.strategy_pool}（JSON 文本 ID 数组）——旧版前端只认这个键，
     * 降级回滚时靠它恢复池。影子写失败只告警不致命（池本体已落库，上游同语义）。
     */
    public void shadowStrategyPool(List<String> pool) {
        try {
            long userId = userContext.currentUserId();
            Map<String, Object> current = new LinkedHashMap<>();
            readValue(userId, "ui_prefs").ifPresent(stored -> {
                if (stored instanceof Map<?, ?> m) {
                    m.forEach((k, v) -> current.put(String.valueOf(k), v));
                }
            });
            current.put("strategy_pool", JSON.writeValueAsString(pool));
            values.upsert(userId, KEY_PREFIX + "ui_prefs", JSON.writeValueAsString(current));
        } catch (Exception e) {
            log.warn("策略池已保存，但 ui_prefs 影子未能更新: {}", e.getMessage());
        }
    }

    private void persist(String configKey, Object value) {
        try {
            values.upsert(userContext.currentUserId(), KEY_PREFIX + configKey,
                    JSON.writeValueAsString(value));
        } catch (JsonProcessingException e) {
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
        keys.add("nav_layout");
        keys.add("ui_prefs");
        // M11-P0.5：regime-batch-params 双键（专用 write 方法不入 SUPPORTED，手动登记
        // 让 GET /preferences 的 stored 覆盖层能读回）
        keys.add("regime_batch_days");
        keys.add("regime_warmup_days");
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
