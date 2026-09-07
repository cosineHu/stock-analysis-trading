package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.LimitBreakPoolEntry;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * fuyao 涨停炸板股票池（endpoints-special-data.md §11）→ {@link LimitBreakPoolEntry}
 * （票 M3-02）。归一口径同 {@link FuyaoLimitUpPoolNormalizer}：thscode canonical、
 * 畸形行跳过、null 保留不补零、数值容忍 number/数值字符串。
 */
public final class FuyaoLimitBreakPoolNormalizer {

    public List<LimitBreakPoolEntry> normalize(JsonNode data) {
        List<LimitBreakPoolEntry> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        for (JsonNode q : data.path("item")) {
            String thscode = FuyaoLimitUpPoolNormalizer.canonical(q);
            if (thscode == null) {
                continue;
            }
            rows.add(new LimitBreakPoolEntry(
                    thscode,
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "name"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "last_price"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "price_change_ratio_pct"),
                    FuyaoLimitUpPoolNormalizer.intOrNull(q, "open_times"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "turnover_ratio_pct"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "turnover")));
        }
        return rows;
    }
}
