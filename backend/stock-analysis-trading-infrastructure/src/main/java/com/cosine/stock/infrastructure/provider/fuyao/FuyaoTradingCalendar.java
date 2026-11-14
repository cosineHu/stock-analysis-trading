package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.TradingCalendar;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * 权威交易日历实现（票15）：fuyao /api/a-share/calendar/trading-days。
 * item[] 元素 {date_ms, date(yyyyMMdd)}，近一年窗口。
 *
 * <p>API Key 无用户上下文（探针路径为全局调度面），走环境变量 FUYAO_API_KEY；
 * 未配置 / 上游失败 / 响应畸形一律 Optional.empty —— 探针降级到下一级
 * （行情时间戳），绝不阻塞轮询。
 */
public class FuyaoTradingCalendar implements TradingCalendar {

    static final DateTimeFormatter BASIC_ISO = DateTimeFormatter.BASIC_ISO_DATE;
    /** 环境变量（与 AdjustmentSyncExe 的 fuyao 兜底同约定）。 */
    static final String ENV_KEY = "FUYAO_API_KEY";

    private final FuyaoClient client;

    public FuyaoTradingCalendar(FuyaoClient client) {
        this.client = client;
    }

    @Override
    public Optional<Set<LocalDate>> tradingDays() {
        try {
            return client.tradingDays(System.getenv(ENV_KEY))
                    .map(data -> parseItems(data.path("item")));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** item[] → 交易日集合；优先可读 date(yyyyMMdd)，缺失时回退 date_ms 北京墙钟。 */
    private static Set<LocalDate> parseItems(JsonNode items) {
        Set<LocalDate> days = new LinkedHashSet<>();
        if (!items.isArray()) {
            return days;
        }
        for (JsonNode item : items) {
            String date = item.path("date").asText(null);
            if (date != null && date.length() == 8) {
                days.add(LocalDate.parse(date, BASIC_ISO));
                continue;
            }
            JsonNode ms = item.get("date_ms");
            if (ms != null && ms.canConvertToLong()) {
                days.add(Instant.ofEpochMilli(ms.asLong())
                        .atZone(MarketSessions.CN_TZ).toLocalDate());
            }
        }
        return days;
    }
}
