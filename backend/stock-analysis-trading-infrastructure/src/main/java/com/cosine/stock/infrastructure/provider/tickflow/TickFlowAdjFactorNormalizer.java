package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.adjustment.AdjustmentEvent;
import com.cosine.stock.domain.market.adjustment.AdjustmentSource;
import com.cosine.stock.domain.market.Thscode;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * TickFlow /v1/klines/ex_factors 响应 → AdjustmentEvent（票14）。
 * data 形状（SDK ex_factors as_dataframe=False）：{symbol: [item...]}，
 * item 字段容错（对齐 TSP kline_sync._normalize_adj_factor）：
 * timestamp(ms)/date → trade_date；adj_factor/ex_factor → 因子；
 * 毫秒时间戳按北京墙钟折算（除权事件戳为北京零点 = UTC 前一日 16:00，
 * 直接 UTC 折算会整体早一天——TSP 对拍实证）。
 * TickFlow 不披露成分 → 事件成分全 0/null，仅携带原始 exFactor。
 */
public class TickFlowAdjFactorNormalizer {

    private static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    public List<AdjustmentEvent> normalize(JsonNode data) {
        List<AdjustmentEvent> events = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return events;
        }
        data.fields().forEachRemaining(symEntry -> {
            String symbol;
            try {
                symbol = Thscode.normalize(symEntry.getKey());
            } catch (IllegalArgumentException e) {
                return;   // 非标的键跳过
            }
            events.addAll(symbolEvents(symbol, symEntry.getValue()));
        });
        return events;
    }

    private static List<AdjustmentEvent> symbolEvents(String symbol, JsonNode items) {
        List<AdjustmentEvent> events = new ArrayList<>();
        for (JsonNode item : items) {
            LocalDate tradeDate = parseDate(item);
            Double factor = parseFactor(item);
            if (tradeDate == null || factor == null || !(factor > 0)) {
                continue;
            }
            events.add(new AdjustmentEvent(symbol, tradeDate, AdjustmentSource.TICKFLOW,
                    0, 0, null, null, factor));
        }
        return events;
    }

    private static LocalDate parseDate(JsonNode item) {
        JsonNode ts = item.path("timestamp");
        if (ts.isNumber()) {
            return Instant.ofEpochMilli(ts.asLong()).atZone(TRADE_ZONE).toLocalDate();
        }
        JsonNode date = item.path("trade_date");
        if (date.isNumber()) {
            return Instant.ofEpochMilli(date.asLong()).atZone(TRADE_ZONE).toLocalDate();
        }
        if (date.isTextual() && !date.asText().isBlank()) {
            return LocalDate.parse(date.asText().substring(0, 10));
        }
        return null;
    }

    private static Double parseFactor(JsonNode item) {
        for (String field : new String[]{"adj_factor", "ex_factor"}) {
            JsonNode v = item.path(field);
            if (v.isNumber()) {
                return v.asDouble();
            }
        }
        return null;
    }
}
