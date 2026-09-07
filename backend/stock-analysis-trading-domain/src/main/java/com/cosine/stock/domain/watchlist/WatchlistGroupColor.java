package com.cosine.stock.domain.watchlist;

import com.cosine.stock.client.exception.WatchlistErrors;

import java.util.Locale;

/**
 * 自选分组颜色（票 M3-01，TSP watchlist.GROUP_COLORS 全量 12 色镜像）：
 * api-contract §2.4 WatchlistGroupColor 字面量联合类型的 Java 侧承载。
 * 缺省 sky（TSP DEFAULT_GROUP_COLOR）；未知颜色 fail-closed 拒绝（不静默回退）。
 */
public enum WatchlistGroupColor {

    SKY, BLUE, INDIGO, VIOLET, FUCHSIA, ROSE, ORANGE, AMBER, LIME, EMERALD, TEAL, CYAN;

    /** TSP DEFAULT_GROUP_COLOR。 */
    public static final WatchlistGroupColor DEFAULT = SKY;

    /** 入库/契约形态：小写 slug（TSP 颜色字面量）。 */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** 解析：null/空白 → 缺省色（TSP {@code color or DEFAULT} 同语义）；未知 → 400。 */
    public static WatchlistGroupColor parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw WatchlistErrors.groupColorInvalid(raw);
        }
    }
}
