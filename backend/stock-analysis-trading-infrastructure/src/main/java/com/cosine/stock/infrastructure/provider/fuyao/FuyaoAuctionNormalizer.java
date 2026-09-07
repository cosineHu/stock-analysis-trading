package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.AuctionQuote;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * fuyao 集合竞价快照（endpoints-auction.md §1）→ {@link AuctionQuote}
 * （票 M3-02）。auction_* 字段 null = 未就绪/停牌状态原样保留（契约避错要点：
 * 不得用零值或模拟行情补齐）。归一口径同涨停池 normalizer。
 */
public final class FuyaoAuctionNormalizer {

    public List<AuctionQuote> normalize(JsonNode data) {
        List<AuctionQuote> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        for (JsonNode q : data.path("item")) {
            String thscode = FuyaoLimitUpPoolNormalizer.canonical(q);
            if (thscode == null) {
                continue;
            }
            rows.add(new AuctionQuote(
                    thscode,
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "name"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "auction_price"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "auction_pct"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "auction_volume"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "auction_amount"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "auction_unmatched"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "pre_close_price"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "open_price"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "last_price"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "float_market_cap")));
        }
        return rows;
    }
}
