package com.cosine.stock.app.notify.executor;

import com.cosine.stock.client.dto.NotifyRouteCmd;
import com.cosine.stock.client.dto.NotifyRouteVO;
import com.cosine.stock.client.exception.NotifyErrors;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.domain.notify.QuietHours;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 事件路由 CRUD（票17）：事件类型 → 渠道集合（单事件可命中多渠道，AC4）+
 * throttle_sec 聚合窗口 + 免打扰时段。渠道必须存在且属于本人（fail-closed，
 * NOTIFY-006）；免打扰时段经领域 {@link QuietHours} 解析（HH:mm，跨午夜窗口）。
 */
@Component
public class NotifyRouteCmdExe {

    private final NotificationRouteStore routeStore;
    private final NotificationChannelRepository channelRepository;
    private final AuditLogRepository auditLogRepository;

    public NotifyRouteCmdExe(NotificationRouteStore routeStore,
                             NotificationChannelRepository channelRepository,
                             AuditLogRepository auditLogRepository) {
        this.routeStore = routeStore;
        this.channelRepository = channelRepository;
        this.auditLogRepository = auditLogRepository;
    }

    /** 设置（upsert）某事件类型的路由。 */
    @Transactional
    public NotifyRouteVO put(long userId, NotifyRouteCmd cmd) {
        EventType eventType = EventType.from(cmd.eventType());
        if (cmd.channelIds() == null || cmd.channelIds().isEmpty()) {
            throw NotifyErrors.routeInvalid("channelIds 不可为空（须至少绑定一个渠道）");
        }
        // JSON 数组反序列化可能产生 Integer：统一经 Number 取值，避免 CCE
        long[] channelIds = cmd.channelIds().stream()
                .mapToLong(id -> ((Number) id).longValue()).toArray();
        for (long channelId : channelIds) {
            channelRepository.findByUserIdAndId(userId, channelId)
                    .orElseThrow(() -> NotifyErrors.routeInvalid(
                            "渠道不存在或不属于当前用户: " + channelId));
        }
        int throttleSec = cmd.throttleSec() == null ? 0 : cmd.throttleSec();
        if (throttleSec < 0 || throttleSec > 86_400) {
            throw NotifyErrors.routeInvalid("throttle_sec 须在 0-86400 之间");
        }
        boolean enabled = cmd.enabled() == null || cmd.enabled();
        LocalTime quietStart = null;
        LocalTime quietEnd = null;
        if ((cmd.quietStart() != null && !cmd.quietStart().isBlank())
                || (cmd.quietEnd() != null && !cmd.quietEnd().isBlank())) {
            QuietHours quiet = QuietHours.parse(cmd.quietStart(), cmd.quietEnd());
            quietStart = quiet.start();
            quietEnd = quiet.end();
        }
        routeStore.upsert(new NotificationRouteStore.NotifyRoute(
                userId, eventType.name(), channelIds, throttleSec, quietStart, quietEnd, enabled, null));
        audit(userId, "put", eventType, channelIds, throttleSec);
        return toVO(routeStore.find(userId, eventType.name()).orElseThrow());
    }

    /**
     * 删除本人某事件类型的路由（M111）。不存在 → 404 NOTIFY-007。
     *
     * <p>为什么需要：此前只有 PUT/list，用户保存路由后**没有任何撤销入口**
     * ——把渠道集合清空会被 NOTIFY-006 拒，等于「只能加不能减」。删除是配置面
     * 的基本操作，不是可选项。
     */
    @Transactional
    public void delete(long userId, String eventType) {
        EventType type = EventType.from(eventType);
        // 先读出来再删：审计要能回答「关掉的是哪条外推」（渠道集合/节流），
        // 只记一个 eventType 等于事后无法追查。
        NotificationRouteStore.NotifyRoute removed = routeStore.find(userId, type.name()).orElse(null);
        if (removed == null || !routeStore.delete(userId, type.name())) {
            throw NotifyErrors.routeNotFound(type.name());
        }
        audit(userId, "delete", type, removed.channelIds(), removed.throttleSec());
    }

    public List<NotifyRouteVO> list(long userId) {
        return routeStore.listByUser(userId).stream().map(NotifyRouteCmdExe::toVO).toList();
    }

    private static NotifyRouteVO toVO(NotificationRouteStore.NotifyRoute route) {
        return new NotifyRouteVO(route.eventType(),
                Arrays.stream(route.channelIds()).boxed().toList(),
                route.throttleSec(),
                route.quietStart() == null ? null : route.quietStart().toString(),
                route.quietEnd() == null ? null : route.quietEnd().toString(),
                route.enabled(), route.updatedAt());
    }

    /** 路由变更审计（NOTIFY_ROUTE_CHANGE）：手工拼 JSON，值先过白名单。 */
    private void audit(long userId, String op, EventType eventType, long[] channelIds, int throttleSec) {
        auditLogRepository.save(new AuditLog(userId, "NOTIFY_ROUTE_CHANGE",
                "{\"op\":\"" + op + "\",\"eventType\":\"" + eventType.name()
                        + "\",\"throttleSec\":" + throttleSec + "}"));
    }
}
