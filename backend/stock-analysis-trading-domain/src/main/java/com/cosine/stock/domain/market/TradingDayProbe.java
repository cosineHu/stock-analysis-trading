package com.cosine.stock.domain.market;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;

/**
 * 交易日三级探针 —— 回答「今天是否 A 股交易日」（移植自 TSP trading_day.py）。
 *
 * 探测链（按确定性排序，先到先得）：
 *   1. 权威交易日历（fuyao）：今天在近一年交易日列表内 ⇔ 交易日；
 *   2. 行情时间戳：max(timestamp) 日期 == 今天 ⇔ 交易日；戳停在上一交易日时，
 *      9:40 开盘缓冲窗内保守视为未知（竞价可能未翻新），窗后判休市；
 *   3. 均不可用 → UNKNOWN：调用方按周几近似继续。
 *
 * 安全约束：
 *   - 周末零成本直判（不打任何请求）；
 *   - 纯读：只产出布尔判定，不落盘、不进管道；
 *   - 结论按 TTL 缓存（交易日 1h / 休市 30min / 未知 5min），误判可自愈；
 *   - 仅用于「降档」（休市不轮询）。
 */
public final class TradingDayProbe {

    /** 戳探针的开盘缓冲窗：此时刻之前戳仍是上一交易日属正常（集合竞价）。 */
    static final LocalTime STALE_BUFFER_UNTIL = LocalTime.of(9, 40);

    static final Duration TTL_TRADING = Duration.ofHours(1);
    static final Duration TTL_HOLIDAY = Duration.ofMinutes(30);
    static final Duration TTL_UNKNOWN = Duration.ofMinutes(5);

    private final Clock clock;
    private final TradingCalendar calendar;
    private final QuoteTimestampProbe quotes;

    private LocalDate cachedDay;
    private TradingDayVerdict cachedVerdict;
    private Instant probedAt = Instant.EPOCH;
    private long probeCount;

    public TradingDayProbe(Clock clock, TradingCalendar calendar, QuoteTimestampProbe quotes) {
        this.clock = Clock.tick(clock, Duration.ofSeconds(1));   // 秒粒度，避免时钟抖动穿 TTL
        this.calendar = calendar;
        this.quotes = quotes;
    }

    public synchronized TradingDayVerdict isTradingDay() {
        ZonedDateTime now = ZonedDateTime.now(clock);
        if (now.getDayOfWeek().getValue() >= 6) {   // 周六/周日零成本直判
            return TradingDayVerdict.NOT_TRADING;
        }
        if (cachedDay != null
                && cachedDay.equals(now.toLocalDate())
                && cachedVerdict != null
                && Duration.between(probedAt, now.toInstant()).compareTo(ttlOf(cachedVerdict)) < 0) {
            return cachedVerdict;
        }
        TradingDayVerdict verdict = probe(now);
        cachedDay = now.toLocalDate();
        cachedVerdict = verdict;
        probedAt = now.toInstant();
        return verdict;
    }

    /** 测试观测：实际执行探测链的次数（缓存命中不计数）。 */
    public synchronized long probeCount() {
        return probeCount;
    }

    private TradingDayVerdict probe(ZonedDateTime now) {
        probeCount++;

        TradingDayVerdict verdict = probeCalendar(now);
        if (verdict == null) {
            verdict = probeTimestamps(now);
        }
        return verdict == null ? TradingDayVerdict.UNKNOWN : verdict;
    }

    private TradingDayVerdict probeCalendar(ZonedDateTime now) {
        return calendar.tradingDays()
                .map(days -> days.contains(now.toLocalDate())
                        ? TradingDayVerdict.TRADING
                        : TradingDayVerdict.NOT_TRADING)
                .orElse(null);
    }

    private TradingDayVerdict probeTimestamps(ZonedDateTime now) {
        return quotes.latestQuoteTimestamp()
                .map(latest -> {
                    LocalDate latestDay = latest.atZone(MarketSessions.CN_TZ).toLocalDate();
                    if (latestDay.equals(now.toLocalDate())) {
                        return TradingDayVerdict.TRADING;
                    }
                    if (now.toLocalTime().isBefore(STALE_BUFFER_UNTIL)) {
                        return null;   // 竞价缓冲窗内不作数
                    }
                    return TradingDayVerdict.NOT_TRADING;
                })
                .orElse(null);
    }

    private static Duration ttlOf(TradingDayVerdict verdict) {
        return switch (verdict) {
            case TRADING -> TTL_TRADING;
            case NOT_TRADING -> TTL_HOLIDAY;
            case UNKNOWN -> TTL_UNKNOWN;
        };
    }
}
