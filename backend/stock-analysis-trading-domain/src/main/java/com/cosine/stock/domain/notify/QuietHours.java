package com.cosine.stock.domain.notify;

import com.cosine.stock.client.exception.NotifyErrors;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;

/**
 * 免打扰时段（票17）：半开窗口 [start, end) —— 含起点、不含终点（end 时刻恢复正常推送）。
 *
 * <p>跨午夜窗口（start &gt; end，如 22:00-07:00）按环形区间判定；
 * start == end 视为全天免打扰（环形公式的自然退化）。缺省（start/end 均缺）= 不启用。
 */
public record QuietHours(LocalTime start, LocalTime end) {

    public QuietHours {
        if (start == null || end == null) {
            throw NotifyErrors.routeInvalid("免打扰时段须同时给出 quiet_start 与 quiet_end");
        }
    }

    /** 是否处于免打扰窗口（含 start、不含 end 的半开区间；跨午夜环形判定）。 */
    public boolean contains(LocalTime time) {
        if (start.equals(end)) {
            return true;   // 全天免打扰
        }
        if (start.isBefore(end)) {
            return !time.isBefore(start) && time.isBefore(end);
        }
        return !time.isBefore(start) || time.isBefore(end);
    }

    /** 解析 "HH:mm" 对（严格格式，解析失败 fail-closed → NOTIFY-006）。 */
    public static QuietHours parse(String startRaw, String endRaw) {
        if ((startRaw == null || startRaw.isBlank()) && (endRaw == null || endRaw.isBlank())) {
            throw NotifyErrors.routeInvalid("quiet_start/quiet_end 须同时给出或同时缺省");
        }
        return new QuietHours(parseTime(startRaw, "quiet_start"), parseTime(endRaw, "quiet_end"));
    }

    private static LocalTime parseTime(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw NotifyErrors.routeInvalid(field + " 缺失（须与另一端点同时给出）");
        }
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw NotifyErrors.routeInvalid(field + " 须为 HH:mm 格式，收到: "
                    + raw.replaceAll("[^0-9:]", ""));
        }
    }
}
