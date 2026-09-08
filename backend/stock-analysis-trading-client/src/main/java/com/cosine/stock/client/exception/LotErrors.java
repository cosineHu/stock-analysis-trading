package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * lots 持仓提醒域错误码（票 M3-08；与 {@link MonitorErrors} 同风格）。
 *
 * <p>TSP app/api/lots.py 的 HTTPException(400, ValueError) 一律映射 400
 * （GlobalExceptionHandler 缺省分支）；「路径定位批次不存在」本票契约定为
 * <b>400</b>（api-contract §2.7 DELETE 未知 id → 400，与票03 monitor-rules
 * 同偏离口径）；TSP monitor_rules.py 的批次托管 409 由 MONITOR-014 承担
 * （见 GlobalExceptionHandler CONFLICT 映射）。
 */
public final class LotErrors {

    /** 路径定位的批次不存在（含跨用户 id 不可见——按工单契约回 400）。 */
    public static final String LOT_NOT_FOUND = "LOT-001";
    /** 路径/载荷 id 非法（非数字串——BIGSERIAL id 的字符串契约形态）。 */
    public static final String LOT_ID_INVALID = "LOT-002";
    /** symbol 非法（空白/不能归一为 thscode 规范形）。 */
    public static final String SYMBOL_INVALID = "LOT-003";
    /** 数值字段非法（qty/cost_price/target_pct/stop_pct/lead_days 类型或取值越界）。 */
    public static final String NUMBER_INVALID = "LOT-004";
    /** 日期字段非法（buy_date/remind_date 须 YYYY-MM-DD）。 */
    public static final String DATE_INVALID = "LOT-005";
    /** 无监控点（止盈%/止损%/到期日至少一项——否则 lot 不产生任何提醒）。 */
    public static final String NO_MONITOR_POINT = "LOT-006";
    /** 该用户批次数已达配置上限（app.monitor.max-lots-per-user）。 */
    public static final String LOT_LIMIT_EXCEEDED = "LOT-007";

    private LotErrors() {
    }

    public static BizException lotNotFound(String id) {
        return new BizException(LOT_NOT_FOUND, "批次不存在: " + safe(id));
    }

    public static BizException idInvalid(String raw) {
        return new BizException(LOT_ID_INVALID, "批次 id 非法 (须为数字): " + safe(raw));
    }

    public static BizException symbolInvalid(String raw) {
        return new BizException(SYMBOL_INVALID, "symbol 不能为空且须为合法标的代码: " + safe(raw));
    }

    public static BizException numberInvalid(String reason) {
        return new BizException(NUMBER_INVALID, reason);
    }

    public static BizException dateInvalid(String field, String raw) {
        return new BizException(DATE_INVALID, field + " 必须是 YYYY-MM-DD: " + safe(raw));
    }

    public static BizException noMonitorPoint() {
        return new BizException(NO_MONITOR_POINT, "止盈% / 止损% / 到期日 至少设置一项 (否则无监控点)");
    }

    public static BizException limitExceeded(int max) {
        return new BizException(LOT_LIMIT_EXCEEDED, "批次数已达上限 (" + max + "), 请先删除部分批次");
    }

    /** 错误信息里只允许回显受限字符并截断，防注入/防泄露/防超长放大（票03 口径）。 */
    private static String safe(String raw) {
        if (raw == null) {
            return "null";
        }
        String filtered = raw.replaceAll("[^a-zA-Z0-9._\\-]", "");
        return filtered.length() <= 64 ? filtered : filtered.substring(0, 64);
    }
}
