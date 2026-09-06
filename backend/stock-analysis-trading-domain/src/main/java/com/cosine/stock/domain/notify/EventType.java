package com.cosine.stock.domain.notify;

import com.cosine.stock.client.exception.NotifyErrors;

import java.util.Locale;

/**
 * 可路由事件类型（票17）：应用事件 → 渠道路由的 key。
 * TEST 供渠道测试端点内部标识用，不接受路由配置。
 */
public enum EventType {

    MONITOR_HIT,
    ABNORMAL,
    REPORT_READY,
    BACKTEST_DONE,
    SYSTEM,
    TEST;

    public static final String ROUTABLE = "MONITOR_HIT/ABNORMAL/REPORT_READY/BACKTEST_DONE/SYSTEM";

    /** 解析事件类型：null/blank/未知 → NOTIFY-005（TEST 不可作为路由事件）。 */
    public static EventType from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw NotifyErrors.eventTypeInvalid(raw);
        }
        try {
            EventType type = valueOf(raw.trim().toUpperCase(Locale.ROOT));
            if (type == TEST) {
                throw NotifyErrors.eventTypeInvalid(raw);
            }
            return type;
        } catch (IllegalArgumentException e) {
            throw NotifyErrors.eventTypeInvalid(raw);
        }
    }
}
