package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * TickFlow 原始日K → 内部 KlineRow 归一（票10）。
 * 契约：timestamp 为 UTC 毫秒，交易日按北京墙钟折算
 * （对齐 TSP datetime.fromtimestamp(ts/1000, Asia/Shanghai) 口径）；
 * volume/amount 缺失或元素 null → 保留 null，禁止补零。
 */
public final class TickFlowDailyNormalizer {

    /** 交易日折算时区：与 TSP SDK 同口径的北京墙钟。 */
    public static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    /** 入参为客户端返回的 data 节点：{symbol: {timestamp:[], open:[], ...}}。 */
    public List<KlineRow> normalize(JsonNode data) {
        List<KlineRow> rows = new ArrayList<>();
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
                LocalDate date = Instant.ofEpochMilli(ts.asLong()).atZone(TRADE_ZONE).toLocalDate();
                rows.add(new KlineRow(
                        thscode,
                        date,
                        compact.path("open").path(i).asDouble(),
                        compact.path("high").path(i).asDouble(),
                        compact.path("low").path(i).asDouble(),
                        compact.path("close").path(i).asDouble(),
                        doubleOrNull(compact, "volume", i),
                        doubleOrNull(compact, "amount", i)));
            }
        });
        rows.sort((a, b) -> a.date().equals(b.date())
                ? a.symbol().compareTo(b.symbol())
                : a.date().compareTo(b.date()));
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
