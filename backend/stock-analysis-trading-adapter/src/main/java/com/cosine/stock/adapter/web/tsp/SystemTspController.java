package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.realtime.IntradayQuotePoller;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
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
 */
@RestController
public class SystemTspController {

    private final RealtimeProperties properties;
    private final IntradayQuotePoller poller;

    public SystemTspController(RealtimeProperties properties, IntradayQuotePoller poller) {
        this.properties = properties;
        this.poller = poller;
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
        body.put("ai_provider", "");
        body.put("ai_base_url", "");
        body.put("ai_api_key_masked", "");
        body.put("has_ai_key", false);
        body.put("ai_model", "");
        body.put("ai_user_agent", "");
        return body;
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
