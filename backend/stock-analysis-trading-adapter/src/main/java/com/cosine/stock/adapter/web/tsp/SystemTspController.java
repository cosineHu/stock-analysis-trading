package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.realtime.IntradayQuotePoller;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    public SystemTspController(RealtimeProperties properties, IntradayQuotePoller poller, Environment env) {
        this.properties = properties;
        this.poller = poller;
        this.env = env;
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
    @org.springframework.web.bind.annotation.PutMapping("/api/analysis-menus/reorder")
    public Map<String, Object> analysisMenusReorder() {
        return Map.of("ok", true);
    }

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
        return body;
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
