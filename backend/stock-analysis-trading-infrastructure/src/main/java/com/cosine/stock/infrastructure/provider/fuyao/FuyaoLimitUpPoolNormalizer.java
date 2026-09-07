package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.LimitUpPoolEntry;
import com.cosine.stock.domain.market.Thscode;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * fuyao 涨停股票池（endpoints-special-data.md §1）→ {@link LimitUpPoolEntry}
 * （票 M3-02）。thscode canonical（畸形行跳过不中止整批）、null = 未披露原样
 * 保留不补零、数值容忍 number 与数值字符串两种线格式（M2-08 同源实测）。
 */
public final class FuyaoLimitUpPoolNormalizer {

    public List<LimitUpPoolEntry> normalize(JsonNode data) {
        List<LimitUpPoolEntry> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        for (JsonNode q : data.path("item")) {
            String thscode = canonical(q);
            if (thscode == null) {
                continue;
            }
            rows.add(new LimitUpPoolEntry(
                    thscode,
                    textOrNull(q, "name"),
                    boolOrNull(q, "is_st"),
                    boolOrNull(q, "is_new"),
                    doubleOrNull(q, "last_price"),
                    doubleOrNull(q, "price_change_ratio_pct"),
                    textOrNull(q, "limit_up_time"),
                    textOrNull(q, "limit_up_reason"),
                    textOrNull(q, "continue_day_text"),
                    intOrNull(q, "continue_day_cnt"),
                    doubleOrNull(q, "seal_money"),
                    doubleOrNull(q, "max_seal_money")));
        }
        return rows;
    }

    static String canonical(JsonNode q) {
        String raw = q.path("thscode").asText(null);
        if (raw == null || raw.isBlank()) {
            return null;    // 缺 thscode 行跳过（与畸形代码同策略），不中止整批
        }
        try {
            return Thscode.normalize(raw);
        } catch (IllegalArgumentException ignored) {
            return null;    // 畸形代码行跳过
        }
    }

    static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    static Boolean boolOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() || !v.isBoolean() ? null : v.asBoolean();
    }

    static Integer intOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull() || (!v.isNumber() && !v.isTextual())) {
            return null;
        }
        try {
            return Integer.parseInt(v.asText().trim());
        } catch (NumberFormatException e) {
            return null;    // 非数值形态 = 未披露语义，不抛不补零
        }
    }

    static Double doubleOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull() || !v.isNumber() && !v.isTextual()) {
            return null;
        }
        double d;
        try {
            d = Double.parseDouble(v.asText());
        } catch (NumberFormatException e) {
            return null;    // 非数值字符串 = 未披露语义，不抛不补零
        }
        return Double.isFinite(d) ? d : null;
    }
}
