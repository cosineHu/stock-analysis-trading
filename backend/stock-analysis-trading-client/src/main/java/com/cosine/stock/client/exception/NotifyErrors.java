package com.cosine.stock.client.exception;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;

/**
 * 推送渠道/事件路由域错误码（票17；与 AuthErrors/LlmErrors 同风格）。
 */
public final class NotifyErrors {

    public static final String CHANNEL_TYPE_INVALID = "NOTIFY-001";
    public static final String SCHEMA_INVALID = "NOTIFY-002";
    public static final String CHANNEL_NOT_FOUND = "NOTIFY-003";
    public static final String NAME_TAKEN = "NOTIFY-004";
    public static final String EVENT_TYPE_INVALID = "NOTIFY-005";
    public static final String ROUTE_INVALID = "NOTIFY-006";
    /** 路由不存在（M111 删除面：本人名下无该事件类型路由）→ 404。 */
    public static final String ROUTE_NOT_FOUND = "NOTIFY-007";

    private NotifyErrors() {
    }

    public static BizException channelTypeInvalid(String raw) {
        return new BizException(CHANNEL_TYPE_INVALID, "不支持的推送渠道类型: " + safe(raw)
                + "（可用 feishu_webhook/wecom_webhook/email/generic_webhook/web_push/android_vendor）");
    }

    /** 渠道 config schema fail-closed（缺字段/错类型/未知字段均拒，AC1）。 */
    public static BizException schemaInvalid(String field, String reason) {
        return new BizException(SCHEMA_INVALID, "推送渠道配置不合法 [" + field + "]: " + reason);
    }

    public static BizException channelNotFound(long channelId) {
        return new BizException(CHANNEL_NOT_FOUND, "推送渠道不存在: " + channelId);
    }

    public static BizException nameTaken(String name) {
        return new BizException(NAME_TAKEN, "推送渠道名已存在: " + safe(name));
    }

    public static BizException eventTypeInvalid(String raw) {
        return new BizException(EVENT_TYPE_INVALID, "不支持的事件类型: " + safe(raw)
                + "（可用 MONITOR_HIT/ABNORMAL/REPORT_READY/BACKTEST_DONE/SYSTEM）");
    }

    /** 路由配置不合法（渠道不存在/不属于本人/免打扰时段无法解析等）。 */
    public static BizException routeInvalid(String reason) {
        return new BizException(ROUTE_INVALID, "事件路由不合法: " + reason);
    }

    /** 路由不存在（M111：删除本人未配置的事件类型路由）。 */
    public static BizException routeNotFound(String eventType) {
        return new BizException(ROUTE_NOT_FOUND, "事件路由不存在: " + safe(eventType)
                + "（本人名下未配置该事件类型）");
    }

    /** 错误回显净化（票03 口径；架构评审候选 1 归一——单点 SafeEcho.sanitize）。 */
    private static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
