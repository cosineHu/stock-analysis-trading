package com.cosine.stock.domain.market;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 交易日三级探针（语义对拍 TSP trading_day.py：True/False/None 三态）。
 */
class TradingDayProbeTest {

    static final ZoneId CN = MarketSessions.CN_TZ;

    /** 可编程日历桩 */
    static final class StubCalendar implements TradingCalendar {
        Set<LocalDate> days;
        boolean available = true;

        @Override
        public Optional<Set<LocalDate>> tradingDays() {
            return available ? Optional.ofNullable(days) : Optional.empty();
        }
    }

    /** 可编程行情戳桩 */
    static final class StubTimestampProbe implements QuoteTimestampProbe {
        Instant latest;

        @Override
        public Optional<Instant> latestQuoteTimestamp() {
            return Optional.ofNullable(latest);
        }
    }

    record Stubs(StubCalendar calendar, StubTimestampProbe quotes) {
    }

    static TradingDayProbe probe(Clock clock, Stubs stubs) {
        return new TradingDayProbe(clock, stubs.calendar(), stubs.quotes());
    }

    static Clock beijingClockAt(LocalDate date, int hour, int minute) {
        return Clock.fixed(
                ZonedDateTimeSkip.of(date, hour, minute).toInstant(), CN);
    }

    // ZonedDateTime.of 的快捷包装（避免测试里重复 ZoneId）
    static final class ZonedDateTimeSkip {
        static ZonedDateTime of(LocalDate d, int h, int m) {
            return ZonedDateTime.of(d, LocalTime.of(h, m), CN);
        }
    }

    @Test
    void weekendIsDefinitelyNotTradingDayWithoutProbes() {
        StubCalendar cal = new StubCalendar();
        cal.days = Set.of(LocalDate.of(2026, 9, 5));   // 即使日历误含周末也应零成本直判
        Stubs stubs = new Stubs(cal, new StubTimestampProbe());
        TradingDayProbe p = probe(beijingClockAt(LocalDate.of(2026, 9, 5), 10, 0), stubs);

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.NOT_TRADING);
    }

    @Test
    void calendarHitIsAuthoritative() {
        LocalDate wed = LocalDate.of(2026, 9, 2);
        StubCalendar cal = new StubCalendar();
        cal.days = Set.of(wed);
        TradingDayProbe p = probe(beijingClockAt(wed, 10, 0), new Stubs(cal, new StubTimestampProbe()));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.TRADING);
    }

    @Test
    void calendarMissIsNotTrading() {
        LocalDate holiday = LocalDate.of(2026, 10, 1);   // 国庆（周四）
        StubCalendar cal = new StubCalendar();
        cal.days = Set.of(LocalDate.of(2026, 9, 30));
        TradingDayProbe p = probe(beijingClockAt(holiday, 10, 0), new Stubs(cal, new StubTimestampProbe()));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.NOT_TRADING);
    }

    @Test
    void timestampProbeTrueWhenStampIsToday() {
        LocalDate tue = LocalDate.of(2026, 9, 1);
        StubTimestampProbe q = new StubTimestampProbe();
        q.latest = ZonedDateTimeSkip.of(tue, 9, 31).toInstant();
        TradingDayProbe p = probe(beijingClockAt(tue, 9, 31),
                new Stubs(unavailable(), q));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.TRADING);
    }

    @Test
    void staleStampInsideOpenBufferIsUnknown() {
        // 戳停上一交易日，但 9:40 缓冲窗内 → 未知（可能是竞价未翻新）
        LocalDate mon = LocalDate.of(2026, 8, 31);
        StubTimestampProbe q = new StubTimestampProbe();
        q.latest = ZonedDateTimeSkip.of(mon.minusDays(3), 15, 0).toInstant();
        TradingDayProbe p = probe(beijingClockAt(mon, 9, 30),
                new Stubs(unavailable(), q));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.UNKNOWN);
    }

    @Test
    void staleStampAfterBufferIsNotTrading() {
        LocalDate mon = LocalDate.of(2026, 8, 31);
        StubTimestampProbe q = new StubTimestampProbe();
        q.latest = ZonedDateTimeSkip.of(mon.minusDays(3), 15, 0).toInstant();
        TradingDayProbe p = probe(beijingClockAt(mon, 9, 41),
                new Stubs(unavailable(), q));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.NOT_TRADING);
    }

    @Test
    void allProbesDownIsUnknown() {
        TradingDayProbe p = probe(beijingClockAt(LocalDate.of(2026, 9, 1), 10, 0),
                new Stubs(unavailable(), new StubTimestampProbe()));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.UNKNOWN);
    }

    @Test
    void unknownVerdictShortTtlRetries() {
        // 未知结论 5 分钟后应重新探测（TSP _TTL_UNKNOWN_S）
        LocalDate tue = LocalDate.of(2026, 9, 1);
        StubTimestampProbe q = new StubTimestampProbe();   // 初始无戳 → 未知
        MutableClock clock = new MutableClock(ZonedDateTimeSkip.of(tue, 10, 0).toInstant(), CN);
        TradingDayProbe p = probe(clock, new Stubs(unavailable(), q));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.UNKNOWN);
        assertThat(p.probeCount()).isEqualTo(1);

        // 4 分钟内：缓存命中，不重探
        clock.advance(Duration.ofMinutes(4));
        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.UNKNOWN);
        assertThat(p.probeCount()).isEqualTo(1);

        // 6 分钟后：重探，此刻戳出现 → 交易日
        clock.advance(Duration.ofMinutes(2));
        q.latest = ZonedDateTimeSkip.of(tue, 10, 5).toInstant();
        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.TRADING);
        assertThat(p.probeCount()).isEqualTo(2);
    }

    @Test
    void holidayEveWithFreshStampIsTradingDay() {
        // 节前（9/30，国庆前一天）：日历不可用，行情戳为今日 → 交易日
        LocalDate eve = LocalDate.of(2026, 9, 30);
        StubTimestampProbe q = new StubTimestampProbe();
        q.latest = ZonedDateTimeSkip.of(eve, 14, 55).toInstant();
        TradingDayProbe p = probe(beijingClockAt(eve, 15, 0), new Stubs(unavailable(), q));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.TRADING);
    }

    @Test
    void dayRolloverInvalidatesCacheEvenWithinTtl() {
        // 跨日：UNKNOWN 结论 5 分钟 TTL 内，但日期翻篇 → 必须重新探测
        LocalDate eve = LocalDate.of(2026, 9, 30);
        StubCalendar cal = new StubCalendar();
        cal.available = false;                           // 首探：日历不可用 → 未知
        MutableClock clock = new MutableClock(ZonedDateTimeSkip.of(eve, 23, 59).toInstant(), CN);
        TradingDayProbe p = probe(clock, new Stubs(cal, new StubTimestampProbe()));

        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.UNKNOWN);
        assertThat(p.probeCount()).isEqualTo(1);

        cal.available = true;                            // 次探：日历可用，仅含 9/30
        cal.days = Set.of(eve);
        clock.advance(Duration.ofMinutes(2));   // 10/1 00:01，仍在 5min TTL 内
        assertThat(p.isTradingDay()).isEqualTo(TradingDayVerdict.NOT_TRADING);
        assertThat(p.probeCount()).isEqualTo(2);
    }

    static StubCalendar unavailable() {
        StubCalendar cal = new StubCalendar();
        cal.available = false;
        return cal;
    }

    /** 可推进的固定时钟 */
    static final class MutableClock extends Clock {
        private Instant instant;
        private final ZoneId zone;

        MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        void advance(Duration d) {
            instant = instant.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
