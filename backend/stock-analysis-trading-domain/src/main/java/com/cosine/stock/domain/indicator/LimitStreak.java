package com.cosine.stock.domain.indicator;

/**
 * 单日连板/连跌计数（TSP enriched 落盘列 consecutive_limit_ups/downs）。
 * 触板日相对前值 +1，未触板清零；首行/无昨收参考价为 0。
 *
 * <p>无涨跌幅日（注册制新股上市初期窗口）：上游中间列 _is_limit_up 为 null
 * （{@code .then(None)}），但落列终值经 {@code when(_is_limit_up.fill_null(False))
 * .then(count).otherwise(0)} 覆盖为 0 且中断连板组——本仓直陈为 0，
 * 与上游落盘值逐行一致（null 仅存在于上游中间表达）。
 */
public record LimitStreak(int ups, int downs) {
}
