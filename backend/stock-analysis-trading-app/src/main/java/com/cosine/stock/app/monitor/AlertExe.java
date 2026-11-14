package com.cosine.stock.app.monitor;

import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.AlertErrors;
import com.cosine.stock.infrastructure.storage.monitor.AlertRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Component;

/**
 * alerts 端点族用例（票 M3-04，api-contract §2.7；语义逐条镜像 TSP
 * app/api/alerts.py + services/alert_store.py，port-trace 同票登记）：
 *
 * <ul>
 *   <li><b>GET /api/alerts</b>：days 缺省 7（TSP MAX_DAYS=7 / alerts.py
 *       `days: int = 7`——<b>查询窗口缺省，非保留窗口</b>，保留窗口为
 *       {@link AlertEventPublisher} 的 30 天惰性清理）；limit 缺省 5000
 *       （TSP MAX_RECORDS）；护栏收敛 days∈[1,365]、limit∈[1,5000]（越界
 *       收口不报错）；source/type 精确过滤；<b>ext_columns 忽略</b>——
 *       alerts 无扩展数据面（watchlist/screener 的 ext JOIN 面不适用于
 *       告警记录），参数仅保持契约形状；total = 本人全部记录数（非过滤
 *       计数，TSP alert_store.count 同语义）；时间倒序；</li>
 *   <li><b>DELETE /api/alerts</b>：清本人全部，{ok, cleared}；</li>
 *   <li><b>DELETE /api/alerts/{ts}</b>：按 ts 删本人记录（SQL 谓词携带
 *       user_id——票03 审查教训），0 行 → 404 ALERT-001（TSP 404 同语义）；</li>
 *   <li><b>POST /api/alerts/seed</b>：演示告警生成（TSP _DEMO_STOCKS ×
 *       _DEMO_TEMPLATES 全量镜像），count 护栏 [1,50]；recent=true 时间戳
 *       从当前时刻逐条倒退 30 秒（最新在前，前端闪烁效果），false 分散于
 *       近 3 天（TSP 60..4320 分钟同窗口）；走 {@link AlertEventPublisher}
 *       的落库+SSE 通道（<b>不外推</b>，TSP seed 同语义）；非幂等——
 *       每次调用真实追加（TSP 同语义；时间戳单调递增天然可区分批次）。</li>
 * </ul>
 */
@Component
public class AlertExe {

    /** GET days 缺省（TSP alerts.py list_alerts `days: int = 7`）。 */
    public static final int DEFAULT_DAYS = 7;
    /** GET limit 缺省（TSP alert_store MAX_RECORDS）。 */
    public static final int DEFAULT_LIMIT = 5000;
    /** seed count 上限（TSP `max(1, min(50, count))` 同款护栏）。 */
    public static final int MAX_SEED_COUNT = 50;

    private final AlertRepository repository;
    private final AlertEventPublisher publisher;
    private final UserContextResolver userContext;
    private final Clock clock;

    public AlertExe(AlertRepository repository,
                    AlertEventPublisher publisher,
                    UserContextResolver userContext,
                    Clock clock) {
        this.repository = repository;
        this.publisher = publisher;
        this.userContext = userContext;
        this.clock = clock;
    }

    /** GET /api/alerts：{alerts, total}（days/limit/source/type 过滤 + ext_columns 忽略）。 */
    public Map<String, Object> list(Integer days, Integer limit, String source, String type) {
        int dayWindow = clamp(days == null ? DEFAULT_DAYS : days, 1, 365);
        int limitWindow = clamp(limit == null ? DEFAULT_LIMIT : limit, 1, DEFAULT_LIMIT);
        long userId = userContext.currentUserId();
        long cutoff = clock.millis() - dayWindow * 86_400_000L;
        List<Map<String, Object>> alerts = new ArrayList<>();
        for (AlertRepository.AlertRow row : repository.list(userId, cutoff, limitWindow, source, type)) {
            alerts.add(shape(row));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("alerts", alerts);
        body.put("total", repository.count(userId));
        return body;
    }

    /** DELETE /api/alerts：清本人全部，返回清除条数。 */
    public Map<String, Object> clear() {
        long userId = userContext.currentUserId();
        int cleared = repository.deleteAll(userId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("cleared", cleared);
        return body;
    }

    /** DELETE /api/alerts/{ts}：按 ts 删本人单条；未命中 → 404 ALERT-001。 */
    public void deleteOne(long ts) {
        long userId = userContext.currentUserId();
        if (repository.deleteByTs(userId, ts) == 0) {
            throw AlertErrors.alertNotFound(ts);
        }
    }

    /** POST /api/alerts/seed：生成演示告警（落库 + 定向 SSE，不外推），返回生成条数。 */
    public int seed(Integer count, Boolean recent) {
        int normalized = clamp(count == null ? 12 : count, 1, MAX_SEED_COUNT);
        boolean recentMode = recent == null || recent;
        long userId = userContext.currentUserId();
        String username = userContext.currentUsername();
        publisher.storeAndBroadcast(userId, username, demoEvents(normalized, recentMode));
        return normalized;
    }

    // ------------------------------------------------------------ 演示数据（TSP alerts.py 全量镜像）

    /** 演示标的池（TSP _DEMO_STOCKS）。 */
    private static final List<String[]> DEMO_STOCKS = List.of(
            new String[]{"600519.SH", "贵州茅台"}, new String[]{"000001.SZ", "平安银行"},
            new String[]{"300750.SZ", "宁德时代"}, new String[]{"002594.SZ", "比亚迪"},
            new String[]{"000858.SZ", "五粮液"}, new String[]{"601318.SH", "中国平安"},
            new String[]{"002475.SZ", "立讯精密"}, new String[]{"600036.SH", "招商银行"},
            new String[]{"000725.SZ", "京东方A"}, new String[]{"300059.SZ", "东方财富"});

    /** 演示模板（TSP _DEMO_TEMPLATES：source / message / signals / severity）。 */
    private static final List<Object[]> DEMO_TEMPLATES = List.of(
            new Object[]{"signal", "MA金叉触发", new String[]{"signal_ma_golden_5_20"}, "info"},
            new Object[]{"signal", "放量突破新高", new String[]{"signal_volume_surge", "signal_n_day_high"}, "warn"},
            new Object[]{"signal", "MACD金叉", new String[]{"signal_macd_golden"}, "info"},
            new Object[]{"signal", "跌破MA20", new String[]{"signal_ma20_breakdown"}, "info"},
            new Object[]{"price", "涨幅超 5%", new String[]{}, "warn"},
            new Object[]{"price", "RSI 极度超卖", new String[]{}, "warn"},
            new Object[]{"price", "跌幅超 3%", new String[]{}, "info"},
            new Object[]{"market", "涨停封板", new String[]{"signal_limit_up"}, "critical"},
            new Object[]{"market", "连板异动", new String[]{"signal_limit_up"}, "warn"},
            new Object[]{"market", "炸板", new String[]{"signal_broken_limit_up"}, "warn"},
            new Object[]{"strategy", "策略「趋势突破」进入 贵州茅台 +2.3%",
                    new String[]{"signal_n_day_high", "signal_volume_surge"}, "info"},
            new Object[]{"strategy", "策略「趋势突破」移出 五粮液 -1.5%",
                    new String[]{"signal_ma20_breakdown"}, "info"},
            new Object[]{"strategy", "策略「新低反转」进入 平安银行 +1.1%",
                    new String[]{"signal_n_day_low"}, "warn"},
            new Object[]{"strategy", "策略「MACD金叉」移出 比亚迪 -0.8%",
                    new String[]{"signal_macd_golden"}, "info"},
            new Object[]{"strategy", "策略「趋势突破」进入 6 只：平安银行、宁德时代、比亚迪、东方财富、招商银行、立讯精密",
                    new String[]{}, "info"},
            new Object[]{"strategy", "策略「MACD金叉」移出 7 只：京东方A、平安银行、五粮液、立讯精密、招商银行、东方财富、比亚迪",
                    new String[]{}, "warn"});

    /** 演示事件集（ts 语义：recent=true 逐条倒退 30 秒最新在前；false 分散近 3 天）。 */
    private List<Map<String, Object>> demoEvents(int count, boolean recentMode) {
        long nowMs = clock.millis();
        List<Map<String, Object>> events = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Object[] template = DEMO_TEMPLATES.get(i % DEMO_TEMPLATES.size());
            String source = (String) template[0];
            String message = (String) template[1];
            String[] signals = (String[]) template[2];
            String severity = (String) template[3];
            String[] stock = DEMO_STOCKS.get(i % DEMO_STOCKS.size());
            String symbol = stock[0];
            String name = stock[1];

            // 策略类型按消息推导 type（TSP 同语义）：进入 → new_entry / 移出 → dropped
            String type = source;
            boolean batchChange = false;
            if ("strategy".equals(source)) {
                if (message.contains("进入")) {
                    type = "new_entry";
                } else if (message.contains("移出")) {
                    type = "dropped";
                }
                batchChange = message.contains("只：");
            }

            ThreadLocalRandom random = ThreadLocalRandom.current();
            long ts = recentMode ? nowMs - (long) i * 30_000
                    : nowMs - random.nextLong(60, 4321) * 60_000L;

            Map<String, Object> event = new LinkedHashMap<>();
            event.put("ts", ts);
            event.put("rule_id", "demo_rule_" + i);
            event.put("rule_name", message);
            event.put("source", source);
            event.put("type", type);
            // 批量变更事件无单标的口径（TSP 同语义：symbol 空串、price/pct 缺省）
            event.put("symbol", batchChange ? "" : symbol);
            event.put("name", name);
            event.put("message", message);
            event.put("price", batchChange ? null : round2(random.nextDouble(8, 1800)));
            event.put("change_pct", batchChange ? null : round4(random.nextDouble(-0.06, 0.098)));
            event.put("signals", new ArrayList<>(List.of(signals)));
            event.put("severity", severity);
            events.add(event);
        }
        return events;
    }

    // ------------------------------------------------------------ 形状/辅助

    /** 契约出参：payload 完整形状 + 列值覆盖（ts/rule_id/source/type 以列为权威）。 */
    private static Map<String, Object> shape(AlertRepository.AlertRow row) {
        Map<String, Object> event = readJson(row.payloadJson());
        event.put("ts", row.ts());
        event.put("rule_id", row.ruleId());
        event.put("source", row.source());
        event.put("type", row.type());
        return event;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private static final ObjectMapper JSON =
            new ObjectMapper();

    private static Map<String, Object> readJson(String json) {
        try {
            return JSON.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("alert payload deserialization failed", e);
        }
    }
}
