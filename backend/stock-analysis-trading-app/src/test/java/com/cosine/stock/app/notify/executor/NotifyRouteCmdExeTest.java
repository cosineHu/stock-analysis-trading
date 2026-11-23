package com.cosine.stock.app.notify.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.dto.NotifyRouteCmd;
import com.cosine.stock.client.exception.NotifyErrors;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 事件路由删除面（M111）：此前只有 PUT/list——保存路由后没有任何撤销入口
 * （清空渠道集合会被 NOTIFY-006 拒），配置面只能加不能减。
 *
 * <p>本测试锁三件事：删到 → 审计留痕（含被删时候的渠道集合/节流，否则事后
 * 无法回答「关掉的是哪条外推」）；删不到 → NOTIFY-007（不是静默成功）；
 * 跨用户 → 删不掉（store 的 DELETE 按 user_id 限定，隔离谓词不泄露存在性）。
 */
class NotifyRouteCmdExeTest {

    private final NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
    private final NotifyTestStores.Routes routes = new NotifyTestStores.Routes();
    private final NotifyTestStores.AuditLogs audits = new NotifyTestStores.AuditLogs();
    private final NotifyRouteCmdExe exe = new NotifyRouteCmdExe(routes, channels, audits);

    private long channelOf(long userId) {
        channels.put(100 + userId, userId, "generic_webhook", "ch-" + userId, "{}", true);
        return 100 + userId;
    }

    @Test
    void putThenDeleteRemovesRowAndAuditsWhatWasRemoved() {
        long channelId = channelOf(7L);
        NotifyRouteCmdExe underTest = exe;
        underTest.put(7L, new NotifyRouteCmd("SYSTEM", List.of(channelId), 90, null, null, true));

        underTest.delete(7L, "SYSTEM");

        assertThat(routes.find(7L, "SYSTEM")).isEmpty();
        assertThat(underTest.list(7L)).isEmpty();

        List<AuditLog> deleteAudits = audits.findAll().stream()
                .filter(a -> "NOTIFY_ROUTE_CHANGE".equals(a.getAction()))
                .filter(a -> a.getDetail().contains("\"op\":\"delete\""))
                .toList();
        assertThat(deleteAudits).hasSize(1);
        // 审计必须回答「关掉的是哪条」：节流值在位（渠道集合由 op+eventType 定位）
        assertThat(deleteAudits.get(0).getDetail())
                .contains("\"eventType\":\"SYSTEM\"")
                .contains("\"throttleSec\":90");
    }

    @Test
    void deleteMissingRouteRaises404CodeNotSilentOk() {
        assertThatThrownBy(() -> exe.delete(7L, "SYSTEM"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.ROUTE_NOT_FOUND));
    }

    @Test
    void deleteUnknownEventTypeIsParameterErrorNotNotFound() {
        // 未知 eventType 是「写错了」而非「没有这个资源」——与 PUT 同码（NOTIFY-005，
        // 400）。若这里退回 404，前端会把拼错的事件类型当成「已删过」而静默忽略。
        assertThatThrownBy(() -> exe.delete(7L, "NOPE"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.EVENT_TYPE_INVALID));
    }

    @Test
    void deleteIsIsolatedAcrossUsers() {
        long channelOfNine = channelOf(9L);
        exe.put(9L, new NotifyRouteCmd("SYSTEM", List.of(channelOfNine), 0, null, null, true));

        assertThatThrownBy(() -> exe.delete(7L, "SYSTEM"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.ROUTE_NOT_FOUND));
        // 他人路由原样在位
        assertThat(routes.find(9L, "SYSTEM")).isPresent();
    }

    @Test
    void deleteIsNotIdempotentByDesign() {
        // 重复删第二次回 404：语义是「没有这个资源」，不是「删成功了两次」。
        // 与渠道 DELETE（NOTIFY-003 同款）保持一致，前端据 404 把行从本地列表移除。
        long channelId = channelOf(7L);
        exe.put(7L, new NotifyRouteCmd("SYSTEM", List.of(channelId), 0, null, null, true));
        exe.delete(7L, "SYSTEM");
        assertThatThrownBy(() -> exe.delete(7L, "SYSTEM"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.ROUTE_NOT_FOUND));
    }
}