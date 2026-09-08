package com.cosine.stock.domain.market;

import java.time.LocalDate;

/**
 * fuyao 个股热榜排名走势点（票 M4-08，endpoints-special-data.md §8 归一形）：
 * hot-stock-rank-trend item[]（单 thscode + 日期区间逐日排名）。
 *
 * <p>某些日期无排名数据属正常行为（契约避错要点）——无排名日上游不产出行，
 * 本形不补行不补零；rank 可空（null = 当日未上榜/未披露，原样保留）。
 */
public record HotRankTrendRow(
        String thscode,
        LocalDate date,
        Integer rank) {
}
