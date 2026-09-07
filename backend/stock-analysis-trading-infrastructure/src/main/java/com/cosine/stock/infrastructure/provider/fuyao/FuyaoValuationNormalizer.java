package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.ValuationSnapshot;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Fuyao 估值快照（票 M2-08）→ {@link ValuationSnapshot}。data.item[] 行字段
 * pe_ttm/pe_mrq/pb_mrq/ps_ttm/pcf_ttm 为最新口径，null = 未披露原样保留；
 * 数值容忍 number 与数值字符串两种线格式（上游混合返回实测存在）。
 */
public final class FuyaoValuationNormalizer {

    public List<ValuationSnapshot> normalize(JsonNode data) {
        List<ValuationSnapshot> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        for (JsonNode q : data.path("item")) {
            String thscodeRaw = q.path("thscode").asText(null);
            if (thscodeRaw == null || thscodeRaw.isBlank()) {
                continue;
            }
            String thscode;
            try {
                thscode = Thscode.normalize(thscodeRaw);
            } catch (IllegalArgumentException ignored) {
                continue;   // 畸形代码行跳过（与缺 thscode 同策略），不中止整批
            }
            rows.add(new ValuationSnapshot(
                    thscode,
                    doubleOrNull(q, "pe_ttm"),
                    doubleOrNull(q, "pe_mrq"),
                    doubleOrNull(q, "pb_mrq"),
                    doubleOrNull(q, "ps_ttm"),
                    doubleOrNull(q, "pcf_ttm")));
        }
        return rows;
    }

    private static Double doubleOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull() || !v.isNumber() && !v.isTextual()) {
            return null;
        }
        double d;
        try {
            d = Double.parseDouble(v.asText());
        } catch (NumberFormatException e) {
            return null;   // 非数值字符串 = 未披露语义，不抛不补零
        }
        return Double.isFinite(d) ? d : null;
    }
}
