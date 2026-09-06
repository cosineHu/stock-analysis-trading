package com.cosine.stock.app.notify.executor;

import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票17 AC6：SYSTEM 事件桥 —— 游标式拉取（新告警只派发一次，历史不回放）、
 * 非 QUALITY_ALERT 行忽略、多用户扇出、告警正文解析、失败不抛出。
 */
class SystemEventBridgeTest {

    static class RecordingRouter implements SystemEventRouter {
        final List<String> routed = new ArrayList<>();

        @Override
        public void route(long userId, String title, String message) {
            routed.add(userId + "|" + title + "|" + message);
        }
    }

    @Test
    void newAlertsDispatchedOnceWithCursor() {
        NotifyTestStores.AuditLogs auditLogs = new NotifyTestStores.AuditLogs();
        RecordingRouter router = new RecordingRouter();
        auditLogs.save(null, "QUALITY_ALERT", "{\"alert\":\"missing_rate_above_threshold\"}");
        SystemEventBridge bridge = new SystemEventBridge(auditLogs, userIds -> List.of(7L), router);

        // 桥构造于历史告警之后：启动前的告警不回放
        assertThat(bridge.flushNewAlerts()).isZero();
        assertThat(router.routed).isEmpty();

        // 新告警到达 → 派发一次
        auditLogs.save(null, "QUALITY_ALERT", "{\"alert\":\"missing_rate_above_threshold\"}");
        assertThat(bridge.flushNewAlerts()).isEqualTo(1);
        assertThat(router.routed).containsExactly("7|数据质量告警|missing_rate_above_threshold");

        // 再次 flush：游标已前移 → 不重复
        assertThat(bridge.flushNewAlerts()).isZero();
        assertThat(router.routed).hasSize(1);
    }

    @Test
    void nonAlertRowsIgnored() {
        NotifyTestStores.AuditLogs auditLogs = new NotifyTestStores.AuditLogs();
        RecordingRouter router = new RecordingRouter();
        SystemEventBridge bridge = new SystemEventBridge(auditLogs, userIds -> List.of(7L), router);
        auditLogs.save(null, "SECRET_WRITE", "{\"provider\":\"x\"}");
        auditLogs.save(1L, "USER_REGISTER", "{}");
        assertThat(bridge.flushNewAlerts()).isZero();
        assertThat(router.routed).isEmpty();
    }

    @Test
    void fansOutToAllUsersWithSystemRoute() {
        NotifyTestStores.AuditLogs auditLogs = new NotifyTestStores.AuditLogs();
        RecordingRouter router = new RecordingRouter();
        SystemEventBridge bridge = new SystemEventBridge(auditLogs, userIds -> List.of(7L, 8L), router);
        auditLogs.save(null, "QUALITY_ALERT", "{\"alert\":\"anomaly_count_above_threshold\"}");

        assertThat(bridge.flushNewAlerts()).isEqualTo(1);
        assertThat(router.routed).containsExactly(
                "7|数据质量告警|anomaly_count_above_threshold",
                "8|数据质量告警|anomaly_count_above_threshold");
    }

    @Test
    void noSystemRoutesMeansNoDispatchButCursorStillMoves() {
        NotifyTestStores.AuditLogs auditLogs = new NotifyTestStores.AuditLogs();
        RecordingRouter router = new RecordingRouter();
        SystemEventBridge bridge = new SystemEventBridge(auditLogs, userIds -> List.of(), router);
        auditLogs.save(null, "QUALITY_ALERT", "{\"alert\":\"x\"}");
        assertThat(bridge.flushNewAlerts()).isEqualTo(1);
        assertThat(router.routed).isEmpty();
        // 游标已前移：即使之后补配路由也不会重复派发旧告警
        assertThat(bridge.flushNewAlerts()).isZero();
    }

    @Test
    void routerFailureIsolatedAndNeverThrown() {
        NotifyTestStores.AuditLogs auditLogs = new NotifyTestStores.AuditLogs();
        SystemEventRouter failing = (userId, title, message) -> {
            throw new IllegalStateException("gateway down");
        };
        SystemEventBridge bridge = new SystemEventBridge(auditLogs, userIds -> List.of(7L), failing);
        auditLogs.save(null, "QUALITY_ALERT", "{\"alert\":\"x\"}");
        // 不抛出（PostMarketPipeline 调用面安全）
        assertThat(bridge.flushNewAlerts()).isEqualTo(1);
    }

    @Test
    void alertMessageFallsBackToRawDetailAndTruncates() {
        AuditLog parsed = new AuditLog(null, "QUALITY_ALERT", "{\"alert\":\"dual_diff_rate\"}");
        assertThat(SystemEventBridge.alertMessage(parsed)).isEqualTo("dual_diff_rate");

        AuditLog nonJson = new AuditLog(null, "QUALITY_ALERT", "plain text");
        assertThat(SystemEventBridge.alertMessage(nonJson)).isEqualTo("plain text");

        AuditLog longOne = new AuditLog(null, "QUALITY_ALERT", "x".repeat(600));
        assertThat(SystemEventBridge.alertMessage(longOne)).hasSize(500);
    }
}
