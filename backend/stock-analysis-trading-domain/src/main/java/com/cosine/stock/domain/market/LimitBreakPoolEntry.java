package com.cosine.stock.domain.market;

/**
 * fuyao 涨停炸板股票池单行（endpoints-special-data.md §11，票 M3-02）。
 * open_times = 开板次数（不是连续涨停天数——契约避错要点）；
 * 集合由上游直接提供，客户端不得用盘口/收盘价重建炸板规则。null 保留。
 */
public record LimitBreakPoolEntry(
        String thscode,
        String name,
        Double lastPrice,
        Double changePct,
        Integer openTimes,
        Double turnoverRatioPct,
        Double turnover) {
}
