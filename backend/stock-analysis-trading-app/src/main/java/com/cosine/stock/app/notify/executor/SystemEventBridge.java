package com.cosine.stock.app.notify.executor;

import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SYSTEM 级事件桥（票17 AC6）：把票15 数据质量告警（audit_logs QUALITY_ALERT，
 * user_id NULL = SYSTEM 级）经通知路由真正送达。
 *
 * <p>设计：
 * <ul>
 *   <li>游标：进程内存态（AtomicLong，构造时初始化为当前最大审计 id —— 启动前的历史
 *       告警不回放；重启后从新游标继续）；{@link #flushNewAlerts()} 拉 id &gt; 游标的
 *       QUALITY_ALERT 行逐条分发，处理后前移游标；</li>
 *   <li>扇出：告警无归属用户 → 派给所有配置了启用 SYSTEM 路由的用户（多用户扇出，
 *       文档化口径；每用户独立走各自的 throttle/免打扰/渠道）；</li>
 *   <li>失败隔离：单用户分发失败记 warn 不中断后续用户；整体异常不抛出 ——
 *       PostMarketPipeline 在质量校验后调用本桥，桥故障不得影响管道状态。</li>
 * </ul>
 */
@Component
public class SystemEventBridge {

    static final String ALERT_ACTION = "QUALITY_ALERT";
    static final int MAX_MESSAGE_LENGTH = 500;

    private static final Logger log = LoggerFactory.getLogger(SystemEventBridge.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AuditLogRepository auditLogs;
    private final SystemRouteReader routeReader;
    private final SystemEventRouter router;
    private final AtomicLong cursor;

    public SystemEventBridge(AuditLogRepository auditLogs,
                             SystemRouteReader routeReader,
                             SystemEventRouter router) {
        this.auditLogs = auditLogs;
        this.routeReader = routeReader;
        this.router = router;
        this.cursor = new AtomicLong(
                auditLogs.findTopByOrderByIdDesc().map(AuditLog::getId).orElse(0L));
    }

    /** 拉取新告警并按 SYSTEM 路由分发；返回分发的告警条数。绝不抛出。 */
    public int flushNewAlerts() {
        List<AuditLog> alerts;
        try {
            alerts = auditLogs.findByActionAndIdGreaterThanOrderByIdAsc(ALERT_ACTION, cursor.get());
        } catch (Exception e) {
            log.warn("system event bridge: fetch alerts failed: {}", e.getMessage());
            return 0;
        }
        if (alerts.isEmpty()) {
            return 0;
        }
        for (AuditLog alert : alerts) {
            cursor.accumulateAndGet(alert.getId(), Math::max);
            dispatch(alert);
        }
        return alerts.size();
    }

    /** 单条告警 → 所有 SYSTEM 路由用户各自分发（扇出；失败隔离）。 */
    private void dispatch(AuditLog alert) {
        String message = alertMessage(alert);
        for (Long userId : routeReader.findUserIdsWithEnabledRoute(EventType.SYSTEM.name())) {
            try {
                router.route(userId, "数据质量告警", message);
            } catch (Exception e) {
                log.warn("system event bridge: dispatch to user {} failed: {}", userId, e.getMessage());
            }
        }
    }

    /** 告警正文取 detail.alert（票15 口径），解析失败按原文；截断防超长。 */
    static String alertMessage(AuditLog alert) {
        String detail = alert.getDetail();
        if (detail != null && !detail.isBlank()) {
            try {
                JsonNode root = JSON.readTree(detail);
                if (root.hasNonNull("alert")) {
                    return root.get("alert").asText();
                }
            } catch (IOException ignored) {
                // 非 JSON 按原文
            }
        }
        String raw = detail == null ? "" : detail;
        return raw.length() <= MAX_MESSAGE_LENGTH ? raw : raw.substring(0, MAX_MESSAGE_LENGTH);
    }
}
