package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.market.Thscode;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Fuyao 行情快照（endpoints-prices.md §1 批量模式）→ 统一 SnapshotQuote（票12）。
 * data.item[]：thscode/last_price/price_change_ratio_pct/open_price/high_price/low_price/
 * prev_price/volume/turnover。批量模式 data.timestamp=null（就绪时间语义，不造时间）。
 */
public final class FuyaoSnapshotNormalizer {

    public List<SnapshotQuote> normalize(JsonNode data) {
        List<SnapshotQuote> quotes = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return quotes;
        }
        for (JsonNode q : data.path("item")) {
            String thscodeRaw = q.path("thscode").asText(null);
            if (thscodeRaw == null || thscodeRaw.isBlank()) {
                continue;
            }
            quotes.add(new SnapshotQuote(
                    Thscode.normalize(thscodeRaw),
                    null,
                    doubleOrNull(q, "last_price"),
                    doubleOrNull(q, "prev_price"),
                    doubleOrNull(q, "open_price"),
                    doubleOrNull(q, "high_price"),
                    doubleOrNull(q, "low_price"),
                    doubleOrNull(q, "volume"),
                    doubleOrNull(q, "turnover"),
                    doubleOrNull(q, "price_change_ratio_pct"),
                    null));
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
}
