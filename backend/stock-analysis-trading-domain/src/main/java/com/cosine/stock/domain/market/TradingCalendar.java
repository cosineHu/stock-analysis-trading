package com.cosine.stock.domain.market;

import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;

/**
 * 权威交易日历来源（fuyao 交易日历端点的领域抽象）。
 * 返回近一年交易日集合；{@link Optional#empty()} 表示日历不可用（未配置/失败）。
 */
public interface TradingCalendar {

    Optional<Set<LocalDate>> tradingDays();
}
