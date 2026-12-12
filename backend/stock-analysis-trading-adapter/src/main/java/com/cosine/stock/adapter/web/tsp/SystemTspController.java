package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.ai.executor.AiProbeExe;
import com.cosine.stock.app.market.executor.IndexQuoteQryExe;
import com.cosine.stock.app.notify.executor.NotifyChannelCmdExe;
import com.cosine.stock.app.realtime.IntradayQuotePoller;
import com.cosine.stock.app.setting.executor.PreferenceWriteExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.core.env.Environment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * TSP 兼容系统/设置端点（票19，api-contract §2.2/§2.3/§2.10，原生 JSON 无 COLA 包装）。
 *
 * <p>M1 点亮所需的「启动关键」只读端点，返回契约形状的合理默认值（[M1-shim]）：
 * 前端 Layout/守卫/告警组件启动即拉取（settings / preferences / capabilities /
 * data/version / quote-interval / minute-refresh 状态），字段缺失会破坏首屏或
 * SSE 刷新开关。持久化偏好属 M2+（票内偏差表记录）。
 * 行情轮询间隔从 app.poll.interval-sec 反映真实值。
 * AI/数据源面读真实 env（dashboard-settings-mirror 票01）：AI_* 三元组经
 * Spring 属性源（FlowTest DynamicPropertyRegistry 可注入），FUYAO_API_KEY 只决定
 * 数据源条目在位性，密钥仅以掩码出契约。
 */
@RestController
public class SystemTspController {

    private final RealtimeProperties properties;
    private final IntradayQuotePoller poller;
    private final Environment env;
    private final IndexQuoteQryExe indexQuotes;
    private final AiProbeExe aiProbeExe;
    private final PreferenceWriteExe preferenceWriteExe;
    private final com.cosine.stock.app.setting.executor.AuctionWindowPrefExe auctionWindowPref;
    private final UserContextResolver userContext;
    private final NotificationChannelRepository channelRepository;
    private final NotifyChannelCmdExe notifyChannelCmdExe;

    public SystemTspController(RealtimeProperties properties, IntradayQuotePoller poller, Environment env,
                               IndexQuoteQryExe indexQuotes,
                               AiProbeExe aiProbeExe,
                               PreferenceWriteExe preferenceWriteExe,
                               com.cosine.stock.app.setting.executor.AuctionWindowPrefExe auctionWindowPref,
                               UserContextResolver userContext,
                               NotificationChannelRepository channelRepository,
                               NotifyChannelCmdExe notifyChannelCmdExe) {
        this.properties = properties;
        this.poller = poller;
        this.env = env;
        this.indexQuotes = indexQuotes;
        this.aiProbeExe = aiProbeExe;
        this.preferenceWriteExe = preferenceWriteExe;
        this.auctionWindowPref = auctionWindowPref;
        this.userContext = userContext;
        this.channelRepository = channelRepository;
        this.notifyChannelCmdExe = notifyChannelCmdExe;
    }

    /** GET /health（api-contract §2.2）：FastAPI 形状的存活探针。 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("version", "0.1.0-m1");
        body.put("mode", "local");
        return body;
    }

    /** GET /api/settings（§2.10 SettingsState）：onboarding_completed=true 防首启误入引导页。 */
    @GetMapping("/api/settings")
    public Map<String, Object> settings() {
        String aiKey = env.getProperty("AI_API_KEY", "");
        String aiBaseUrl = env.getProperty("AI_BASE_URL", "");
        String aiModel = env.getProperty("AI_MODEL_NAME", "");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "none");
        body.put("tickflow_api_key_masked", "");
        body.put("has_tickflow_key", false);
        body.put("tier_label", "local-m1");
        body.put("current_endpoint", "");
        body.put("probe_log", List.of());
        body.put("missing_caps", List.of());
        body.put("extras_caps", List.of());
        body.put("onboarding_completed", true);
        body.put("ai_provider", env.getProperty("agentscope.model.provider", "openai"));
        body.put("ai_base_url", aiBaseUrl);
        body.put("ai_api_key_masked", mask(aiKey));
        body.put("has_ai_key", !aiKey.isBlank());
        body.put("ai_configured", ModelFactory.isConfigured(aiKey, aiBaseUrl, aiModel));
        body.put("ai_model", aiModel);
        body.put("ai_user_agent", "");
        var auth = SecurityContextHolder
                .getContext().getAuthentication();
        body.put("username", auth == null || !auth.isAuthenticated()
                || "anonymousUser".equals(auth.getName()) ? null : auth.getName());
        return body;
    }

    /**
     * GET /api/settings/data-sources（上游 settings.py list_data_sources 契约）：
     * builtin 静态列出本仓两个市场数据源（tickflow 对齐上游条目；fuyao datasets 按
     * FuyaoClient 实有能力族命名）；插件/自定义源机制未建，恒空列表。
     */
    @GetMapping("/api/settings/data-sources")
    public Map<String, Object> dataSources() {
        Map<String, Object> tickflow = new LinkedHashMap<>();
        tickflow.put("name", "tickflow");
        tickflow.put("display_name", "TickFlow");
        tickflow.put("datasets", List.of("daily", "adj_factor", "realtime", "minute"));
        boolean fuyaoEnabled = !env.getProperty("FUYAO_API_KEY", "").isBlank();
        Map<String, Object> fuyao = new LinkedHashMap<>();
        fuyao.put("name", "fuyao");
        fuyao.put("display_name", fuyaoEnabled ? "Fuyao" : "Fuyao（未配置 Key）");
        fuyao.put("datasets", List.of("daily", "snapshot", "adj_factor", "valuations",
                "limit_up", "auction", "anomaly", "hot_list", "dump"));
        fuyao.put("path", null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("builtin", List.of(tickflow, fuyao));
        body.put("plugins", List.of());
        body.put("custom", List.of());
        body.put("errors", List.of());
        body.put("config_dir", "");
        return body;
    }

    /** GET /api/strategies/ai/status（自定义信号弹窗消费）：AI 三元组配置态。 */
    @GetMapping("/api/strategies/ai/status")
    public Map<String, Object> aiStatus() {
        String aiKey = env.getProperty("AI_API_KEY", "");
        String aiBaseUrl = env.getProperty("AI_BASE_URL", "");
        String aiModel = env.getProperty("AI_MODEL_NAME", "");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configured", ModelFactory.isConfigured(aiKey, aiBaseUrl, aiModel));
        body.put("has_key", !aiKey.isBlank());
        body.put("has_model", !aiModel.isBlank());
        body.put("provider", env.getProperty("agentscope.model.provider", "openai"));
        return body;
    }

    /**
     * GET /api/analysis-menus（Layout 挂载即拉，缺则每页 toast 404）：用户自建
     * 扩展分析菜单。本仓无 ext_data 维度面与菜单持久化 → 诚实空表（侧栏「分析」
     * 组不渲染额外项；不臆造菜单）。形状对齐上游 {items: AnalysisMenu[]}。
     */
    @GetMapping("/api/analysis-menus")
    public Map<String, Object> analysisMenus() {
        return Map.of("items", List.of());
    }

    /** PUT /api/analysis-menus/reorder：菜单项恒空，重排为幂等 no-op。 */
    @PutMapping("/api/analysis-menus/reorder")
    public Map<String, Object> analysisMenusReorder() {
        return Map.of("ok", true);
    }


    /** GET /api/settings/capability-matrix：能力×源路由矩阵（parity 清扫）。
     *  本仓数据源=tickflow(none 档)+fuyao：fuyao 真实提供 日K/复权因子/财务
     *  （financial=个股详情财务区块已消费 fuyao financials，2026-09-14 点亮）；
     *  实时全推/分钟/五档为 TickFlow/本地管道面 → usable=false 如实（fuyao
     *  snapshot 是快照非推送，不虚报 realtime）。 */
    @GetMapping("/api/settings/capability-matrix")
    public Map<String, Object> capabilityMatrix() {
        boolean fuyaoReady = !env.getProperty("FUYAO_API_KEY", "").isBlank();
        List<Map<String, Object>> caps = new ArrayList<>();
        caps.add(cap("daily_data_provider", "日线数据", "日K 线拉取", "daily",
                "tickflow", false, fuyaoReady));
        caps.add(cap("realtime_data_provider", "实时行情", "盘中实时推送", "realtime",
                "tickflow", false, false));
        caps.add(cap("minute_data_provider", "分钟数据", "分钟 K 线", "minute",
                "tickflow", false, false));
        caps.add(cap("full_minute_data_provider", "全量分钟", "全市场分钟落盘", "full_minute",
                "tickflow", false, false));
        caps.add(cap("depth5_data_provider", "五档行情", "盘口五档与封板修正", "depth5",
                "tickflow", false, false));
        caps.add(cap("adj_factor_provider", "复权因子", "前/后复权因子", "adj_factor",
                "tickflow", false, fuyaoReady));
        caps.add(cap("financial_data_provider", "财务数据", "财报三表与指标", "financial",
                "tickflow", false, fuyaoReady));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tickflow_tier", "none");
        body.put("capabilities", caps);
        return body;
    }

    private Map<String, Object> cap(String id, String label, String desc, String field,
                                    String current, boolean tfAvailable, boolean usable) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("label", label);
        m.put("desc", desc);
        m.put("field", field);
        m.put("default", "tickflow");
        m.put("tf_tier", tfAvailable ? "free" : "pro");
        m.put("tf_available", tfAvailable);
        m.put("usable", usable);
        m.put("current", current);
        m.put("current_display", current);
        m.put("effective", current);
        m.put("effective_display", current);
        m.put("candidates", List.of());
        m.put("pending", List.of());
        return m;
    }

    /** GET /api/settings/ai：AI 配置当前态（env 驱动，掩码出契约；界面覆写未开放）。 */
    @GetMapping("/api/settings/ai")
    public Map<String, Object> aiSettings() {
        return settings();
    }

    /** POST /api/settings/ai：env 驱动部署不支持界面覆写（如实 400，AI 已在位）。 */
    @PostMapping("/api/settings/ai")
    public Map<String, Object> saveAiSettings() {
        throw new BizException("SETTINGS-AI-001",
                "AI 由 .env 配置管理（AI_API_KEY/AI_BASE_URL/AI_MODEL_NAME），本部署不支持界面覆写");
    }

    /** DELETE /api/settings/ai：同上，不支持清空。 */
    @DeleteMapping("/api/settings/ai")
    public Map<String, Object> clearAiSettings() {
        throw new BizException("SETTINGS-AI-001", "AI 由 .env 配置管理，不支持界面清空");
    }

    /**
     * POST /api/settings/ai/test：草稿连通性测试（上游 {@code probe_ai_config} 对偶）。
     *
     * <p>用表单当前值探测，<b>不保存任何配置</b>——与保存解耦，测试失败不会把坏配置
     * 落盘（上游注释记录的动机：旧实现先保存再测试，失败时坏配置已被状态栏展示为已连接）。
     * 表单值为空时回落 env。
     *
     * <p>本仓 AI 由 .env 驱动、界面覆写明确 400，因此响应带 {@code applied=false} +
     * {@code note}：测试通过只代表「这些值能连通」，保存改动仍然不生效。不回传这句
     * 用户会以为点测试成功等于配置改好了。
     *
     * <p>失败仍返回 200 + {@code ok=false}（前端内联展示在徽章，不触发全局 toast）。
     */
    @PostMapping("/api/settings/ai/test")
    public Map<String, Object> testAiSettings(@RequestBody(required = false) Map<String, Object> req) {
        Map<String, Object> safe = req == null ? Map.of() : req;
        AiProbeExe.ProbeResult result = aiProbeExe.probe(
                asText(safe.get("api_key")), asText(safe.get("base_url")), asText(safe.get("model")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", result.ok());
        if (result.ok()) {
            body.put("model", result.model());
            body.put("response", result.response());
        } else {
            body.put("error", result.error());
            body.put("error_type", result.errorType());
        }
        body.put("applied", result.applied());
        body.put("note", result.note());
        return body;
    }

    private static String asText(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** GET /api/settings/endpoints：端点发现清单（本部署固定官方源，清单空）。 */
    @GetMapping("/api/settings/endpoints")
    public Map<String, Object> endpoints() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", 1);
        body.put("description", "本部署数据源固定，无备选端点");
        body.put("endpoints", List.of());
        return body;
    }

    /** POST /api/settings/tickflow-key：none 档部署不消费 TickFlow Key（如实拒绝）。 */
    @PostMapping("/api/settings/tickflow-key")
    public Map<String, Object> saveTickflowKey() {
        throw new BizException("SETTINGS-TF-001", "本部署为 local/none 档，不消费 TickFlow Key");
    }

    /** GET /api/settings/preferences/limit-ladder-monitor/run：合成 GET 兜底
     *  （真实动作是 POST；GET 只读返回未启用态，不触发执行）。 */
    @GetMapping("/api/settings/preferences/limit-ladder-monitor/run")
    public Map<String, Object> ladderRunStatus() {
        return Map.of("ok", false, "count", 0, "msg", "本部署未启用连板梯队监控定时执行");
    }

    /** POST /api/settings/data-sources/test：无自定义源可测（语义拒绝，非 404）。 */
    @PostMapping("/api/settings/data-sources/test")
    public Map<String, Object> testSource() {
        throw new BizException("SETTINGS-DS-001", "本部署无自定义数据源可测试");
    }

    /** POST /api/settings/plugin-key：插件机制未开放（语义拒绝，非 404）。 */
    @PostMapping("/api/settings/plugin-key")
    public Map<String, Object> savePluginKey() {
        throw new BizException("SETTINGS-PLUG-001", "插件数据源机制本部署未开放");
    }

    /** POST /api/settings/data-sources/reload：数据源清单为静态投影，重载幂等。 */
    @PostMapping("/api/settings/data-sources/reload")
    public Map<String, Object> reloadSources() {
        return Map.of("ok", true, "count", 2);
    }

    /** POST /api/capabilities/redetect：能力面为静态投影，重探幂等。 */
    @PostMapping("/api/capabilities/redetect")
    public Map<String, Object> redetect() {
        return Map.of("ok", true);
    }

    /** POST /api/data/refresh-cache（上游语义：重建服务端内存缓存，不同步数据）：
     *  本仓真实缓存 = 指数行情 TTL memo（强失效重建）；enriched 直读 parquet 无缓存。 */
    @PostMapping("/api/data/refresh-cache")
    public Map<String, Object> refreshCache() {
        indexQuotes.invalidate();
        return Map.of("ok", true);
    }

    /** 破坏性维护操作统一守门：不 404、给明确拒绝语义（防误删本地数据面）。 */
    private Map<String, Object> maintenanceDisabled() {
        return Map.of("ok", false, "msg", "本部署未开放该维护操作（防止误删本地数据面）");
    }

    @PostMapping("/api/data/clear")
    public Map<String, Object> dataClear() {
        return maintenanceDisabled();
    }

    @PostMapping("/api/kline/extend_history")
    public Map<String, Object> klineExtendHistory() {
        return maintenanceDisabled();
    }

    @PostMapping("/api/kline/clear_minute")
    public Map<String, Object> klineClearMinute() {
        return maintenanceDisabled();
    }

    @PostMapping("/api/kline/repair_daily")
    public Map<String, Object> klineRepairDaily() {
        return maintenanceDisabled();
    }

    @PostMapping("/api/kline/sync_minute")
    public Map<String, Object> klineSyncMinute() {
        return maintenanceDisabled();
    }

    @PostMapping("/api/kline/sync_minute_single")
    public Map<String, Object> klineSyncMinuteSingle() {
        return maintenanceDisabled();
    }

    @PostMapping("/api/kline/reload_minute_day")
    public Map<String, Object> klineReloadMinuteDay() {
        return maintenanceDisabled();
    }

    @PostMapping("/api/kline/rebuild_enriched")
    public Map<String, Object> klineRebuildEnriched() {
        return maintenanceDisabled();
    }

    // POST /api/index/sync_instruments 幂等 ok 假面已撤（checkpoint §三十三：
    // IndexTspController 承接真同步面——CI 实测 Ambiguous mapping 教训：
    // 加路由前先全仓 grep 端点路径，stub 撤除与新路由同一提交）

    /** 上游 secrets_store.mask 语义：4+6•+4；长度不足 8 全掩码；空串原样。 */
    private static String mask(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        if (key.length() <= 8) {
            return "•".repeat(key.length());
        }
        return key.substring(0, 4) + "••••••" + key.substring(key.length() - 4);
    }

    /**
     * GET /api/settings/preferences（§2.10 Preferences）：契约形状默认值。
     * realtime_quotes_enabled=true 使 Layout SSE quotes_updated 刷新生效；
     * sse_refresh_pages={} 语义为「未显式关闭的页面全部刷新」（前端 pages[p] !== false）。
     */
    @GetMapping("/api/settings/preferences")
    public Map<String, Object> preferences() {
        Map<String, Object> body = preferenceDefaults();
        var auth = SecurityContextHolder
                .getContext().getAuthentication();
        body.put("username", auth == null || !auth.isAuthenticated()
                || "anonymousUser".equals(auth.getName()) ? null : auth.getName());
        // 用户已写入的偏好覆盖默认值——不叠这一层，PUT 的改动下次读回就被默认值盖掉，
        // 开关看起来「保存成功但没生效」。
        Long userId = userContext.currentUserIdOrNull();
        if (userId != null) {
            body.putAll(preferenceWriteExe.stored(userId));
        }
        return body;
    }

    /** GET /api/settings/preferences/{name}：按名取单项（parity 清扫：PUT-only 路径的
     *  合成 GET 也不再 404）；未知名 404 诚实。登录态下 stored 覆盖层参与合并——
     *  与列表端点同语义（否则「PUT 成功但单键 GET 读回旧默认」的假失败，M11-P0.5
     *  regime 开关实测踩中）。 */
    @GetMapping("/api/settings/preferences/{name}")
    public Map<String, Object> preferenceByName(@PathVariable String name) {
        Object value = preferenceDefaults().get(name);
        if (value == null && name.startsWith("wecom")) {
            value = "";
        }
        if (value == null) {
            throw new BizException("PREF-404", "未知偏好项: " + name);
        }
        Long userId = userContext.currentUserIdOrNull();
        if (userId != null) {
            Object stored = preferenceWriteExe.read(userId, name).orElse(null);
            if (stored != null) {
                return Map.of(name, stored);
            }
        }
        return Map.of(name, value);
    }

    private Map<String, Object> preferenceDefaults() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("realtime_quotes_enabled", true);
        body.put("watchlist_groups_in_nav", false);
        body.put("minute_sync_enabled", false);
        body.put("minute_sync_days", 3);
        body.put("minute_sync_segment_days", 1);
        body.put("minute_refresh_enabled", false);
        body.put("minute_refresh_interval", 60);
        body.put("daily_data_provider", "tickflow");
        body.put("adj_factor_provider", "tickflow");
        body.put("minute_data_provider", "tickflow");
        body.put("full_minute_data_provider", "tickflow");
        body.put("minute_history_days", null);
        body.put("depth5_data_provider", "tickflow");
        body.put("realtime_data_provider", "tickflow");
        body.put("financial_data_provider", null);
        body.put("data_source_job_timeout_s", 600);
        body.put("data_source_long_job_timeout_s", 3600);
        body.put("minute_batch_compress", false);
        body.put("daily_batch_compress", false);
        body.put("realtime_pull_stock", true);
        body.put("realtime_pull_etf", false);
        body.put("pipeline_pull_a_share", true);
        body.put("pipeline_pull_etf", false);
        body.put("pipeline_pull_index", false);
        body.put("pipeline_regime_enabled", false);
        body.put("regime_batch_days", 3);
        body.put("regime_warmup_days", 30);
        body.put("pipeline_index_symbols", "000001.SH,399001.SH,399006.SH");
        body.put("pipeline_schedule", Map.of("hour", 15, "minute", 30));
        body.put("instruments_schedule", Map.of("hour", 8, "minute", 30));
        body.put("enriched_batch_size", 300);
        body.put("index_daily_batch_size", 50);
        body.put("limit_ladder_monitor_enabled", false);
        body.put("depth_polling_interval", 3);
        body.put("depth_finalize_time", Map.of("hour", 15, "minute", 10));
        body.put("review_schedule", Map.of("enabled", false, "hour", 15, "minute", 30));
        body.put("review_push_channels", List.of());
        body.put("sse_refresh_pages", Map.of());
        body.put("strategy_monitor_enabled", false);
        body.put("strategy_monitor_ids", List.of());
        body.put("system_notify_enabled", false);
        body.put("nav_order", List.of());
        body.put("nav_hidden", List.of());
        body.put("screener_auto_run", false);
        body.put("minute_intraday_refresh", false);
        body.put("minute_intraday_refresh_interval", 60);
        // monitor_ext_fields 含显式 null 值（契约允许），Map.of 不接受 null，需 LinkedHashMap
        Map<String, Object> monitorExt = new LinkedHashMap<>();
        monitorExt.put("concept", null);
        monitorExt.put("industry", null);
        body.put("monitor_ext_fields", monitorExt);
        // 可写偏好的契约缺省值（与 PreferenceWriteExe 落库键一一对应）：
        // 前端 Preferences 接口把这些标为必填，缺键会让 Settings 页读 undefined。
        body.put("dashboard_layout", null);
        body.put("watchlist_columns", null);
        body.put("screener_result_columns", null);
        // v0.3.36 导航布局 v1 与界面偏好权威副本（hydrateUiPrefs 靠 ui_prefs 键存在与否
        // 决定是否回填——键缺失会让 localStorage-only 的偏好永远不上推）
        body.put("nav_layout", null);
        body.put("ui_prefs", Map.of());
        body.put("assistant_mask_enabled", true);
        body.put("assistant_auto_approve_actions", false);
        body.put("backtest_worker_rss_limit_gib", 0);
        return body;
    }

    /**
     * GET /api/settings/preferences/auction-strategy-window（M155，上游同名偏好
     * 契约镜像）：竞价评估窗 {enabled, start, end, default_start, default_end}。
     * PUT 走泛型 {@code PUT /api/settings/preferences/{slug}} →
     * PreferenceWriteExe 委托 {@code AuctionWindowPrefExe}（SYSTEM 层三键）。
     */
    @GetMapping("/api/settings/preferences/auction-strategy-window")
    public Map<String, Object> auctionStrategyWindow() {
        return auctionWindowPref.current();
    }

    /** GET /api/settings/preferences/quote-interval（§2.10）：interval 反映 app.poll.interval-sec。 */
    @GetMapping("/api/settings/preferences/quote-interval")
    public Map<String, Object> quoteInterval() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("interval", properties.getPoll().getIntervalSec());
        body.put("min_interval", 3);
        body.put("max_interval", 60);
        return body;
    }

    /**
     * PUT /api/settings/preferences/{slug}：偏好写开关（上游 `settings.py` 46 个 PUT 的对偶）。
     *
     * <p>分两类（详见 {@link PreferenceWriteExe} 类注释）：值由前端读回的键<b>落库</b>
     * （导航顺序、看板布局、列配置、遮罩等，开关真的生效）；要生效需要本仓不存在的
     * 后端子系统的键<b>如实拒绝</b>（400 + 具体原因），替代原来的 404 噪音。
     *
     * <p>为什么不全部落库：`minute-sync` 落库后用户会看到「已开启」，而分钟同步调度
     * 根本不存在——那是说了做不到，比 404 更糟。
     */
    @PutMapping("/api/settings/preferences/{slug}")
    public Map<String, Object> writePreference(
            @PathVariable String slug,
            @RequestBody(required = false) Map<String, Object> body) {
        return preferenceWriteExe.write(slug, body);
    }

    /**
     * POST /api/settings/preferences/webhook-test：webhook 连通性测试真做
     * （撤 PREF-501；上游 settings.py:1655-1714 同语义，本仓化落点=通知渠道面——
     * 偏好键 feishu-webhook 等在本仓显式无落点（PreferenceWriteExe 指明替代路径），
     * 渠道配置权威副本在 /api/settings/notify/channels）。
     *
     * <p>契约：body {@code {channel: feishu|wecom|custom|email}}；<b>永远 200</b>
     * {@code {ok, detail}}（上游刻意不抛 4xx——前端 TestResult 红绿渲染靠 detail）。
     * channel → 渠道类型映射后取该用户第一条同类型渠道复用渠道 testSend
     * （同生产推送路径；max_attempts 语义由 gateway 单次尝试承担）。
     */
    @PostMapping("/api/settings/preferences/webhook-test")
    public Map<String, Object> testWebhookPreference(
            @RequestBody(required = false) Map<String, Object> body) {
        String channel = body == null ? "" : String.valueOf(body.getOrDefault("channel", ""));
        String typeCode = switch (channel) {
            case "feishu" -> "feishu_webhook";
            case "wecom" -> "wecom_webhook";
            case "custom" -> "generic_webhook";
            case "email" -> "email";
            default -> null;
        };
        if (typeCode == null) {
            return Map.of("ok", false, "detail", "未知推送渠道: " + channel);
        }
        Long userId = userContext.currentUserIdOrNull();
        if (userId == null) {
            return Map.of("ok", false, "detail", "尚未登录，无法测试推送渠道");
        }
        var matched = channelRepository.findByUserIdOrderByIdAsc(userId).stream()
                .filter(c -> typeCode.equals(c.getChannelType()))
                .findFirst();
        if (matched.isEmpty()) {
            String label = switch (channel) {
                case "feishu" -> "飞书 Webhook";
                case "wecom" -> "企业微信 Webhook";
                case "custom" -> "自定义 Webhook";
                default -> "邮件 SMTP";
            };
            return Map.of("ok", false, "detail", "尚未配置" + label + "，请先在通知渠道添加");
        }
        var result = notifyChannelCmdExe.testSend(userId, matched.get().getId());
        if (result.ok()) {
            return Map.of("ok", true, "detail", "测试消息已发送, 请检查对应接收端");
        }
        return Map.of("ok", false, "detail", "推送失败：网络不可达或地址/密钥不正确，详情见后端日志");
    }

    /** POST /api/settings/preferences/limit-ladder-monitor/run：巡检子系统未建 → 如实拒绝。 */
    @PostMapping("/api/settings/preferences/limit-ladder-monitor/run")
    public Map<String, Object> runLimitLadderMonitor() {
        throw new BizException("PREF-501", "限价阶梯巡检本部署未建，无法触发");
    }

    /**
     * GET /api/settings/preferences/watchlist-columns：自选列配置（未保存 → null，前端用内置列）。
     *
     * <p>前端 {@code lib/watchlist-columns.ts} 的加载顺序是「后端 → localStorage → 默认」，
     * 后端回 null 表示「没自定义」，正好让它回退——不能回空数组（会被当成「用户隐藏了所有列」）。
     */
    @GetMapping("/api/settings/preferences/watchlist-columns")
    public Map<String, Object> watchlistColumns() {
        return columnPreference("watchlist_columns");
    }

    /** GET /api/settings/preferences/screener-result-columns：策略结果列配置（同上语义）。 */
    @GetMapping("/api/settings/preferences/screener-result-columns")
    public Map<String, Object> screenerResultColumns() {
        return columnPreference("screener_result_columns");
    }

    /** 列配置读取：登录用户取自己的；未登录/未保存 → null。 */
    private Map<String, Object> columnPreference(String configKey) {
        Long userId = userContext.currentUserIdOrNull();
        Object columns = userId == null
                ? null
                : preferenceWriteExe.read(userId, configKey).orElse(null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("columns", columns);
        return body;
    }

    /** GET /api/settings/minute-refresh/status（§2.3）：全量分钟落盘服务 M1 未建，恒不可用。 */
    @GetMapping("/api/settings/minute-refresh/status")
    public Map<String, Object> minuteRefreshStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("available", false);
        body.put("enabled", false);
        body.put("running", false);
        body.put("healthy", false);
        body.put("in_trading_hours", poller.isTradingHoursNow());
        body.put("gate_reason", "not_implemented_m1");
        body.put("rounds", 0);
        return body;
    }

    /** GET /api/capabilities（§2.3）：本地上限未知，返回空能力表。 */
    @GetMapping("/api/capabilities")
    public Map<String, Object> capabilities() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("label", "local-m1");
        body.put("capabilities", Map.of());
        return body;
    }

    /** GET /api/data/version（§2.3）：数据面版本标识。 */
    @GetMapping("/api/data/version")
    public Map<String, Object> dataVersion() {
        return Map.of("version", "0.1.0-m1");
    }
}
