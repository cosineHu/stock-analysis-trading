package com.cosine.stock.domain.market;

/**
 * fuyao 热榜/飙升榜单行（票 M4-08，endpoints-special-data.md §5/§6 归一形）：
 * hot-stock-list（热股榜）与 skyrocket-list（飙升榜）item[] 同构（7 字段）。
 *
 * <p>null = 上游未披露原样保留（禁止补零——heat/rank_change/rank_trend 可空）；
 * thscode 已 canonical（畸形行在归一层跳过，不入本形）。榜单排名属市场客观数据
 * （快照累积时序表的行源），有延迟不构成交易信号（契约避错要点）。
 */
public record HotListRow(
        String thscode,
        String ticker,
        String name,
        Integer rank,
        Double heat,
        Integer rankChange,
        String rankTrend) {
}
