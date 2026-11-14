package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.market.Thscode;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * TickFlow /v1/quotes data 数组 → 统一 SnapshotQuote（票12）。
 * 字段名对齐 SDK Quote 模型：symbol/last_price/prev_close/open/high/low/volume/amount/timestamp(ms)。
 * 无 change_pct 字段 → 按 (last-prev)/prev 推导，prev 缺失/0 → null。
 */
public final class TickFlowQuoteNormalizer {

    public List<SnapshotQuote> normalize(JsonNode data) {
        List<SnapshotQuote> quotes = new ArrayList<>();
        if (data == null || !data.isArray()) {
            return quotes;
        }
        for (JsonNode q : data) {
            String symbol = q.path("symbol").asText(null);
            if (symbol == null || symbol.isBlank()) {
                continue;
            }
            String thscode = Thscode.normalize(symbol);
            Double last = doubleOrNull(q, "last_price");
            Double prev = doubleOrNull(q, "prev_close");
            JsonNode ts = q.get("timestamp");
            quotes.add(new SnapshotQuote(
                    thscode,
                    textOrNull(q, "name"),
                    last,
                    prev,
                    doubleOrNull(q, "open"),
                    doubleOrNull(q, "high"),
                    doubleOrNull(q, "low"),
                    doubleOrNull(q, "volume"),
                    doubleOrNull(q, "amount"),
                    SnapshotQuote.deriveChangePct(last, prev),
                    ts != null && ts.canConvertToLong() ? ts.asLong() : null));
        }
        quotes.sort(Comparator.comparing(SnapshotQuote::symbol));
        return quotes;
    }

    private static Double doubleOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        return v.asDouble();
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        String text = v.asText();
        return text.isBlank() ? null : text;
    }
}
