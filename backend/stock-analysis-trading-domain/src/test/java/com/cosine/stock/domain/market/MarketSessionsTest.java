package com.cosine.stock.domain.market;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 市场时段判定与已交易分钟数（语义对拍 TSP market_time.py）。
 */
class MarketSessionsTest {

    static final ZoneId CN = MarketSessions.CN_TZ;

    @Test
    void classifyBoundaries() {
        assertThat(MarketSessions.classify(ZonedDateTime.of(2026, 9, 4, 9, 29, 59, 0, CN)))
                .isEqualTo(MarketSession.PRE_MARKET);
        assertThat(MarketSessions.classify(ZonedDateTime.of(2026, 9, 4, 9, 30, 0, 0, CN)))
                .isEqualTo(MarketSession.CONTINUOUS_MORNING);
        assertThat(MarketSessions.classify(ZonedDateTime.of(2026, 9, 4, 11, 30, 0, 0, CN)))
                .isEqualTo(MarketSession.CONTINUOUS_MORNING);   // 上端点含（TSP <=）
        assertThat(MarketSessions.classify(ZonedDateTime.of(2026, 9, 4, 11, 30, 1, 0, CN)))
                .isEqualTo(MarketSession.LUNCH_BREAK);
        assertThat(MarketSessions.classify(ZonedDateTime.of(2026, 9, 4, 13, 0, 0, 0, CN)))
                .isEqualTo(MarketSession.CONTINUOUS_AFTERNOON);
        assertThat(MarketSessions.classify(ZonedDateTime.of(2026, 9, 4, 15, 0, 0, 0, CN)))
                .isEqualTo(MarketSession.CONTINUOUS_AFTERNOON); // 上端点含
        assertThat(MarketSessions.classify(ZonedDateTime.of(2026, 9, 4, 15, 0, 1, 0, CN)))
                .isEqualTo(MarketSession.AFTER_CLOSE);
    }

    @Test
    void continuousOnlyOnWeekday() {
        // 周六盘中时刻不属于连续竞价
        ZonedDateTime saturday = ZonedDateTime.of(2026, 9, 5, 10, 0, 0, 0, CN);
        assertThat(saturday.getDayOfWeek().getValue()).isEqualTo(6);
        assertThat(MarketSessions.isContinuousSession(saturday)).isFalse();
        // 工作日盘中属于
        assertThat(MarketSessions.isContinuousSession(
                ZonedDateTime.of(2026, 9, 4, 10, 0, 0, 0, CN))).isTrue();
    }

    @Nested
    class TradingMinutesElapsed {

        @Test
        void beforeOpenIsZero() {
            assertThat(MarketSessions.tradingMinutesElapsed(
                    ZonedDateTime.of(2026, 9, 4, 9, 0, 0, 0, CN))).isZero();
        }

        @Test
        void morningSessionAccumulates() {
            assertThat(MarketSessions.tradingMinutesElapsed(
                    ZonedDateTime.of(2026, 9, 4, 10, 30, 0, 0, CN))).isEqualTo(60.0);
            assertThat(MarketSessions.tradingMinutesElapsed(
                    ZonedDateTime.of(2026, 9, 4, 11, 30, 0, 0, CN))).isEqualTo(120.0);
        }

        @Test
        void lunchHoldsMorningTotal() {
            assertThat(MarketSessions.tradingMinutesElapsed(
                    ZonedDateTime.of(2026, 9, 4, 12, 0, 0, 0, CN))).isEqualTo(120.0);
        }

        @Test
        void afternoonAccumulatesFrom120() {
            assertThat(MarketSessions.tradingMinutesElapsed(
                    ZonedDateTime.of(2026, 9, 4, 14, 0, 0, 0, CN))).isEqualTo(180.0);
        }

        @Test
        void afterCloseIsFullDay() {
            assertThat(MarketSessions.tradingMinutesElapsed(
                    ZonedDateTime.of(2026, 9, 4, 16, 0, 0, 0, CN))).isEqualTo(240.0);
        }

        @Test
        void weekendIsFullDay() {
            // TSP 语义：非交易日 = 240，避免量比被折算成 0
            assertThat(MarketSessions.tradingMinutesElapsed(
                    ZonedDateTime.of(2026, 9, 5, 10, 0, 0, 0, CN))).isEqualTo(240.0);
        }
    }

    @Test
    void localDateHelpersUseBeijingZone() {
        assertThat(MarketSessions.cnToday()).isEqualTo(LocalDate.now(CN));
        assertThat(MarketSessions.cnNow().getZone()).isEqualTo(CN);
        assertThat(MarketSessions.tradingMinutesElapsed(
                ZonedDateTime.of(2026, 9, 4, 10, 0, 0, 0, CN))).isEqualTo(30.0);
    }
}
