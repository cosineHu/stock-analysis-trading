package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * TickFlow /v1/klines/batch(period=1m) → MinuteKlineRow（票12）。
 * timestamp 为 UTC 毫秒，按北京墙钟折算为分钟 datetime（与日K同口径，
 * 对齐 TSP datetime.fromtimestamp(ts/1000, Asia/Shanghai)）。
 * open/volume/amount 缺失或元素 null → 保留 null，禁止补零。
 */
public final class TickFlowMinuteNormalizer {

    public static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    /** 入参为客户端返回的 data 节点：{symbol: {timestamp:[], open:[], ...}}。 */
    public List<MinuteKlineRow> normalize(JsonNode data) {
        List<MinuteKlineRow> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        data.fields().forEachRemaining(entry -> {
            String thscode = Thscode.normalize(entry.getKey());
            JsonNode compact = entry.getValue();
            JsonNode timestamps = compact.path("timestamp");
            int n = timestamps.size();
            for (int i = 0; i < n; i++) {
                JsonNode ts = timestamps.get(i);
                if (ts == null || !ts.canConvertToLong()) {
                    continue;
                }
                LocalDateTime datetime = Instant.ofEpochMilli(ts.asLong()).atZone(TRADE_ZONE).toLocalDateTime();
                rows.add(new MinuteKlineRow(
                        thscode,
                        datetime,
                        doubleOrNull(compact, "open", i),
                        compact.path("high").path(i).asDouble(),
                        compact.path("low").path(i).asDouble(),
                        compact.path("close").path(i).asDouble(),
                        doubleOrNull(compact, "volume", i),
                        doubleOrNull(compact, "amount", i)));
            }
        });
        rows.sort(Comparator
                .comparing(MinuteKlineRow::datetime)
                .thenComparing(MinuteKlineRow::symbol));
        return rows;
    }

    private static Double doubleOrNull(JsonNode compact, String field, int i) {
        JsonNode array = compact.get(field);
        if (array == null || array.isNull()) {
            return null;
        }
        JsonNode value = array.size() > i ? array.get(i) : null;
        if (value == null || value.isNull()) {
            return null;
        }
        return value.asDouble();
    }
}
