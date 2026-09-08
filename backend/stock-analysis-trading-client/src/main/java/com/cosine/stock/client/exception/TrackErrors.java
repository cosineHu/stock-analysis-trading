package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * track 注册跟踪域错误码（票 M4-09；与 {@link MonitorErrors} 同风格）。
 *
 * <p>注册跟踪（CONTEXT.md：记账非告警）端点族 /api/track/* 的 fail-closed 校验面：
 * 创建时参数快照校验不过一律 400（策略 id 未知、params 对 schema 非法、matcher
 * 数值非法、日期形态非法）；路径定位注册不存在（含跨用户 id 不可见）→ 400。
 */
public final class TrackErrors {

    /** strategy_ref / entry_strategies / exit_strategies 含未知策略 id（26 builtin 之外）。 */
    public static final String STRATEGY_UNKNOWN = "TRACK-001";
    /** params 快照对策略 schema 校验失败（StrategyParams fail-closed）。 */
    public static final String PARAMS_INVALID = "TRACK-002";
    /** matcher 撮合配置非法（口径/费用/槽位等字段形态或取值）。 */
    public static final String MATCHER_INVALID = "TRACK-003";
    /** symbols / start_date 快照字段非法（形态/日期不可解析）。 */
    public static final String SNAPSHOT_FIELD_INVALID = "TRACK-004";
    /** 注册序列化体积超护栏（单条 ≤ 64KB，防超大 jsonb 存储与响应放大）。 */
    public static final String SNAPSHOT_TOO_LARGE = "TRACK-005";
    /** 路径定位的注册不存在（含跨用户 id 不可见——回 400，MonitorErrors 同款）。 */
    public static final String REGISTRATION_NOT_FOUND = "TRACK-006";
    /** 注册状态迁移非法（pause/resume 语义与当前态不符——幂等放行同态，仅拒残缺态）。 */
    public static final String STATUS_INVALID = "TRACK-007";
    /** 观测查询区间参数非法（from &gt; to / limit 越界）。 */
    public static final String QUERY_INVALID = "TRACK-008";
    /** 该用户注册数已达配置上限（app.track.max-registrations-per-user）。 */
    public static final String REGISTRATION_LIMIT_EXCEEDED = "TRACK-009";

    private TrackErrors() {
    }

    public static BizException registrationNotFound(long id) {
        return new BizException(REGISTRATION_NOT_FOUND, "跟踪注册不存在: " + id);
    }

    public static BizException strategyUnknown(String id) {
        return new BizException(STRATEGY_UNKNOWN, "未知策略 id: " + safe(id));
    }

    /**
     * 错误消息回显净化（MonitorErrors.safe 同款）：白名单字符过滤 + 64 字符截断——
     * 防注入/防泄露/防超长放大（请求体可达 MB 级，原样回显会进入响应体与 WARN 日志）。
     */
    public static String safe(String raw) {
        if (raw == null) {
            return "null";
        }
        String filtered = raw.replaceAll("[^a-zA-Z0-9._\\-]", "");
        return filtered.length() <= 64 ? filtered : filtered.substring(0, 64);
    }
}
