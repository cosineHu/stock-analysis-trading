package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.adjustment.AdjustmentEvent;
import com.cosine.stock.domain.market.adjustment.AdjustmentSource;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * fuyao corporate-actions/adjustment-factors 响应 → AdjustmentEvent（票14）。
 * data 形状（endpoints-prices.md §3）：{thscode, ticker, item:[...]}，
 * item：{ex_date_ms(北京零点毫秒), dividend_per_share, per_share_bonus,
 * allotment_ratio?, allotment_price?}（端点表格未列配股字段，dump schema 有——
 * 存在即取，缺失为 null；全零成分事件原样透传，由推导侧拒绝造数）。
 */
public class FuyaoAdjustmentNormalizer {

    private static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    public List<AdjustmentEvent> normalize(JsonNode data) {
        List<AdjustmentEvent> events = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return events;
        }
        String symbol;
        try {
            symbol = Thscode.normalize(data.path("thscode").asText());
        } catch (IllegalArgumentException e) {
            return events;
        }
        for (JsonNode item : data.path("item")) {
            JsonNode exMs = item.path("ex_date_ms");
            if (!exMs.isNumber()) {
                continue;
            }
            LocalDate exDate = Instant.ofEpochMilli(exMs.asLong()).atZone(TRADE_ZONE).toLocalDate();
            events.add(new AdjustmentEvent(
                    symbol,
                    exDate,
                    AdjustmentSource.FUYAO,
                    num(item, "dividend_per_share"),
                    num(item, "per_share_bonus"),
                    numOrNull(item, "allotment_ratio"),
                    numOrNull(item, "allotment_price"),
                    null));
        }
        return events;
    }

    private static double num(JsonNode item, String field) {
        JsonNode v = item.get(field);
        return v != null && v.isNumber() ? v.asDouble() : 0.0;
    }

    private static Double numOrNull(JsonNode item, String field) {
        JsonNode v = item.get(field);
        return v != null && v.isNumber() ? v.asDouble() : null;
    }
}
