package com.cosine.stock.app.monitor;

import com.cosine.stock.app.notify.executor.NotifyDispatchExe;
import com.cosine.stock.app.realtime.AlertPushPort;
import com.cosine.stock.domain.monitor.MonitorRules;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.storage.monitor.AlertRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 告警单一发布口（票 M3-04）：落库 → SSE {@code strategy_alert} 广播 →
 * NotifyDispatchExe 外推三步链；「任一通道失败不阻断其余」：
 * <ul>
 *   <li><b>落库</b>（alerts 表 + (user_id, ts) 索引）为主通道，失败即整体失败
 *       （存储故障不该伪造「已发布」）；写时惰性清理：插入后顺手删同用户超过
 *       保留窗口（app.monitor.alert-retention-days，默认 30 天）的旧行——
 *       TSP alert_store prune 的惰性化（不建定时任务，工单明示二选一）；</li>
 *   <li><b>SSE</b>（adapter 注册表，§2.1 data={alerts:[StrategyAlertEvent]}，
 *       全局扇出——TSP quote_service.push_alerts 同语义）失败吞掉留 WARN，
 *       不影响已落库记录；</li>
 *   <li><b>外推</b>经既有 {@link NotifyDispatchExe}（MONITOR_HIT 路由：
 *       无路由/停用 → 仅落库+SSE 不报错；throttle 聚合/免打扰/多渠道失败
 *       隔离全部复用其自身语义），防御性 try/catch 留 WARN。</li>
 * </ul>
 *
 * <p>票 M3-07：publish 链前插入可选 {@link AlertReasonEnricher} 原因富化
 * （canonical 化后注入——落库/SSE/外推三面同带；失败降级为无原因不阻断，
 * 见 {@link AnomalyReasonExe} 注入点声明）。
 * <p>事件形状：canonical 化为 api-contract §2.7 AlertEvent 契约键全集
 * （缺源 null 保留、不补零），存储 payload 与 SSE 元素共用同一 Map——
 * §2.1 StrategyAlertEvent 键为其中子集（逐键对齐）。ts = 毫秒 epoch
 * （契约 number），缺省取注入时钟。
 */
@Component
public class AlertEventPublisher {

    /** 保留窗口默认天数（写时惰性清理；TSP MAX_DAYS=7 的宽化，工单默认 30）。 */
    public static final int DEFAULT_RETENTION_DAYS = 30;

    /** 每用户告警条数上限（TSP MAX_RECORDS=5000 镜像；与天数窗口取交集）。 */
    public static final int DEFAULT_MAX_RECORDS = 5000;

    /** source 列护栏（V14 VARCHAR(32)）；内部生成值防御性截断。 */
    static final int MAX_SOURCE_LENGTH = 32;
    /** type 列护栏（V14 VARCHAR(64)）。 */
    static final int MAX_TYPE_LENGTH = 64;

    private static final Logger log = LoggerFactory.getLogger(AlertEventPublisher.class);

    /** AlertEvent 契约键全集（§2.7 interface AlertEvent 声明序；ext 键跟在其后）。 */
    static final List<String> CONTRACT_KEYS = List.of(
            "ts", "rule_id", "rule_name", "source", "type",
            "symbol", "name", "message", "price", "change_pct",
            "signals", "severity", "strategy_id", "conditions", "logic",
            "sector_kind", "sector_key", "sector_name", "sector_source_field",
            "sector_value", "sector_level", "window_change_pct", "coverage_ratio",
            "valid_count", "total_count", "up_count", "down_count", "leader",
            "abnormal_window", "abnormal_value", "abnormal_threshold", "abnormal_closeness");

    private final AlertRepository repository;
    private final Optional<AlertPushPort> sse;
    private final NotifyDispatchExe notify;
    private final Optional<AlertReasonEnricher> reasonEnricher;
    private final Clock clock;
    private final long retentionDays;
    private final int maxRecords;

    public AlertEventPublisher(AlertRepository repository,
                               Optional<AlertPushPort> sse,
                               NotifyDispatchExe notify,
                               Optional<AlertReasonEnricher> reasonEnricher,
                               Clock clock,
                               @Value("${app.monitor.alert-retention-days:"
                                       + DEFAULT_RETENTION_DAYS + "}") int retentionDays,
                               @Value("${app.monitor.alert-max-records:"
                                       + DEFAULT_MAX_RECORDS + "}") int maxRecords) {
        this.repository = repository;
        this.sse = sse;
        this.notify = notify;
        this.reasonEnricher = reasonEnricher;
        this.clock = clock;
        this.retentionDays = Math.max(1, retentionDays);
        this.maxRecords = Math.max(1, maxRecords);
    }

    /**
     * 全链发布（落库 + SSE + 外推）。返回 canonical 化后的事件（含解析后的 ts）。
     * {@code username} 用于 SSE 定向推送（多用户隔离：告警只推归属用户连接）。
     * 发布前三步链前先经 {@link AlertReasonEnricher} 原因富化（票 M3-07：
     * canonical 化后注入使落库/SSE/外推三面同带；失败降级无原因不阻断——
     * 富化器契约 + 此处防御性 catch 双保险）。seed 演示数据
     * （{@link #storeAndBroadcast}）不富化（不打扰外部渠道、不打上游）。
     */
    public Map<String, Object> publish(long userId, String username, Map<String, Object> event) {
        Map<String, Object> canonical = canonicalize(event);
        try {
            reasonEnricher.ifPresent(enricher -> enricher.enrich(canonical));
        } catch (RuntimeException e) {
            log.warn("alert reason enrich failed (published without reason): {}", e.getMessage());
        }
        store(userId, List.of(canonical));
        broadcast(username, List.of(canonical));
        dispatchNotify(userId, canonical);
        return canonical;
    }

    /**
     * 落库 + 定向 SSE 推送（<b>不外推</b>）。seed 演示数据专用——TSP alerts.py
     * seed 同语义（append_many + push_alerts，不走 webhook），演示数据不打扰
     * 外部渠道。返回 canonical 化后的事件列表。
     */
    public List<Map<String, Object>> storeAndBroadcast(long userId, String username,
                                                       List<Map<String, Object>> events) {
        List<Map<String, Object>> canonical = new ArrayList<>(events.size());
        for (Map<String, Object> event : events) {
            canonical.add(canonicalize(event));
        }
        store(userId, canonical);
        broadcast(username, canonical);
        return canonical;
    }

    // ------------------------------------------------------------ 内部

    /**
     * 落库 + 写时惰性保留清理（天数窗口 + 条数上限取交集，TSP prune 双条件镜像）。
     * 逐行 autocommit 提交（非批原子——中途失败已插入行留存，如实声明）。
     */
    private void store(long userId, List<Map<String, Object>> events) {
        for (Map<String, Object> event : events) {
            repository.insert(userId, tsOf(event), ruleIdOf(event),
                    textOf(event.get("source")), textOf(event.get("type")), writeJson(event));
        }
        long pruned = repository.pruneBefore(userId,
                clock.millis() - retentionDays * 86_400_000L);
        int capped = repository.capLatest(userId, maxRecords);
        if (pruned > 0 || capped > 0) {
            log.info("alert retention pruned: user={} expired={} overCap={}", userId, pruned, capped);
        }
    }

    /** SSE 定向推送（失败吞掉留 WARN——不阻断已落库记录与其余通道）。 */
    private void broadcast(String username, List<Map<String, Object>> events) {
        try {
            sse.ifPresentOrElse(push -> push.pushStrategyAlerts(username, events), () -> { });
        } catch (RuntimeException e) {
            log.warn("strategy_alert broadcast failed (alert persisted): {}", e.getMessage());
        }
    }

    /** 外推（MONITOR_HIT 路由；无路由不报错。防御性 catch——路由面故障不阻断响应）。 */
    private void dispatchNotify(long userId, Map<String, Object> event) {
        try {
            String title = titleOf(event);
            String message = textOf(event.get("message"));
            if (message.isBlank()) {
                message = title;
            }
            notify.dispatch(userId, EventType.MONITOR_HIT, title, message);
        } catch (RuntimeException e) {
            log.warn("notify dispatch failed (alert persisted): {}", e.getMessage());
        }
    }

    /** canonical 化：契约键全集按声明序输出（缺源 null 保留），ext 键跟在其后。 */
    private Map<String, Object> canonicalize(Map<String, Object> input) {
        Map<String, Object> source = input == null ? Map.of() : input;
        Map<String, Object> canonical = new LinkedHashMap<>();
        for (String key : CONTRACT_KEYS) {
            canonical.put(key, source.containsKey(key) ? source.get(key) : null);
        }
        // ts 兜底：缺省/非数值 → 注入时钟毫秒 epoch（契约 number）
        if (!(canonical.get("ts") instanceof Number)) {
            canonical.put("ts", clock.millis());
        }
        // source/type 必填：内部生成值防御性兜底 + 列长护栏（见 AlertExe 对外校验）
        if (textOf(canonical.get("source")).isBlank()) {
            canonical.put("source", "strategy");
        }
        if (textOf(canonical.get("type")).isBlank()) {
            canonical.put("type", textOf(canonical.get("source")));
        }
        canonical.put("source", clamp(textOf(canonical.get("source")), MAX_SOURCE_LENGTH));
        canonical.put("type", clamp(textOf(canonical.get("type")), MAX_TYPE_LENGTH));
        canonical.put("rule_id", ruleIdOf(canonical));
        // signals 缺省空数组（TSP 事件恒带该键）
        if (!(canonical.get("signals") instanceof List<?>)) {
            canonical.put("signals", new ArrayList<>());
        }
        // ext 富化键（契约 [key: string]: unknown）保序附加
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (!CONTRACT_KEYS.contains(entry.getKey())) {
                canonical.put(entry.getKey(), entry.getValue());
            }
        }
        return canonical;
    }

    /** rule_id 形态收口：ID_RE 通过则保留，否则 null（列 VARCHAR(40) 同形）。 */
    private static String ruleIdOf(Map<String, Object> event) {
        String ruleId = textOf(event.get("rule_id"));
        return MonitorRules.ID_RE.matcher(ruleId).matches() ? ruleId : null;
    }

    private static long tsOf(Map<String, Object> event) {
        Object ts = event.get("ts");
        return ts instanceof Number n ? n.longValue() : 0L;
    }

    /** 外推标题：rule_name 优先，type/source 兜底（组装稳定，测试可断言）。 */
    static String titleOf(Map<String, Object> event) {
        String title = textOf(event.get("rule_name"));
        if (!title.isBlank()) {
            return title;
        }
        title = textOf(event.get("type"));
        return title.isBlank() ? textOf(event.get("source")) : title;
    }

    private static String textOf(Object raw) {
        return raw == null ? "" : String.valueOf(raw);
    }

    private static String clamp(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static String writeJson(Map<String, Object> event) {
        try {
            return JSON.writeValueAsString(event);
        } catch (Exception e) {
            throw new IllegalStateException("alert event serialization failed", e);
        }
    }
}
