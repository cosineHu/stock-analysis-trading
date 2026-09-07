package com.cosine.stock.domain.market;

/**
 * fuyao 集合竞价快照单行（endpoints-auction.md §1，票 M3-02）。
 * stage=live（竞价实时）/final（竞价终态）由请求侧选择；auction_* 数值 null =
 * 未就绪/停牌等状态原样保留（契约：不得用零值或模拟行情补齐空字段）。
 * pre_close_price 供竞价触板判定（PriceLimits 涨停价 × ±0.005 容差口径）。
 */
public record AuctionQuote(
        String thscode,
        String name,
        Double auctionPrice,
        Double auctionPct,
        Double auctionVolume,
        Double auctionAmount,
        Double auctionUnmatched,
        Double preClosePrice,
        Double openPrice,
        Double lastPrice,
        Double floatMarketCap) {
}
