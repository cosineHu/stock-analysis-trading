package com.cosine.stock.domain.indicator;

/**
 * 单日连板/连跌计数（TSP enriched 落盘列 consecutive_limit_ups/downs）。
 * 触板日相对前值 +1，未触板清零；首行/无昨收参考价为 0。
 */
public record LimitStreak(int ups, int downs) {
}
