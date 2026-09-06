package com.cosine.stock.app.realtime;

import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.domain.market.TradingDayProbe;
import com.cosine.stock.domain.market.TradingDayVerdict;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票15：交易日探针接入轮询门控。
 * NOT_TRADING（权威日历判定休市）→ 跳过；UNKNOWN（探测源不可用）→ 保持周几近似继续；
 * 探针异常不阻塞轮询。
 */
class IntradayQuotePollerProbeTest {

    static final Clock MONDAY_1000_CN = Clock.fixed(
            Instant.parse("2026-09-07T02:00:00Z"), ZoneId.of("UTC"));   // 北京周一 10:00（连续竞价）
    static final LocalDate MONDAY = LocalDate.of(2026, 9, 7);

    SnapshotQuote quote(String symbol) {
        return new SnapshotQuote(symbol, null, 10.0, 9.5, 9.8, 10.1, 9.7, 100.0, 1000.0, 5.26, 1767576660000L);
    }

    IntradayQuotePoller poller(RealtimeProperties props, TradingCalendar calendar,
                               AtomicInteger fetches) {
        TradingDayProbe probe = new TradingDayProbe(
                MONDAY_1000_CN, calendar, () -> Optional.empty());
        return new IntradayQuotePoller(symbols -> {
            fetches.incrementAndGet();
            return List.of(quote("600519.SH"));
        }, new SnapshotCache(Clock.systemUTC()), Optional.empty(), props, MONDAY_1000_CN,
                Optional.of(probe));
    }

    @Test
    void notTradingVerdictSkipsFetch() {
        AtomicInteger fetches = new AtomicInteger();
        RealtimeProperties props = new RealtimeProperties();
        IntradayQuotePoller poller = poller(props,
                () -> Optional.of(Set.of(MONDAY.minusDays(3))), fetches);   // 日历不含周一 → 休市

        poller.tickSafe();
        assertThat(fetches.get()).isZero();                       // 节假日剔除：不回源
        assertThat(poller.isTradingHoursNow()).isFalse();
    }

    @Test
    void unknownVerdictKeepsWeekdayApproximation() {
        AtomicInteger fetches = new AtomicInteger();
        RealtimeProperties props = new RealtimeProperties();
        // 双源均不可用 → UNKNOWN：周几近似继续（工作日盘中照常轮询）
        IntradayQuotePoller poller = poller(props, Optional::empty, fetches);

        poller.tickSafe();
        assertThat(fetches.get()).isEqualTo(1);
        assertThat(poller.isTradingHoursNow()).isTrue();
    }

    @Test
    void tradingVerdictPollsNormally() {
        AtomicInteger fetches = new AtomicInteger();
        RealtimeProperties props = new RealtimeProperties();
        IntradayQuotePoller poller = poller(props,
                () -> Optional.of(Set.of(MONDAY)), fetches);

        poller.tickSafe();
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    void probeDisabledByConfigFallsBackToSessionGate() {
        AtomicInteger fetches = new AtomicInteger();
        RealtimeProperties props = new RealtimeProperties();
        props.getPoll().setTradingDayProbe(false);
        IntradayQuotePoller poller = poller(props,
                () -> Optional.of(Set.of()), fetches);   // 即使探针判休市也不参与门控

        poller.tickSafe();
        assertThat(fetches.get()).isEqualTo(1);          // 周一盘中：周几近似放行
    }

    @Test
    void probeExceptionDoesNotBlockPolling() {
        AtomicInteger fetches = new AtomicInteger();
        RealtimeProperties props = new RealtimeProperties();
        TradingDayProbe throwing = new TradingDayProbe(MONDAY_1000_CN, () -> {
            throw new IllegalStateException("calendar endpoint down");
        }, () -> Optional.empty());
        IntradayQuotePoller poller = new IntradayQuotePoller(symbols -> {
            fetches.incrementAndGet();
            return List.of(quote("600519.SH"));
        }, new SnapshotCache(Clock.systemUTC()), Optional.empty(), props, MONDAY_1000_CN,
                Optional.of(throwing));

        poller.tickSafe();
        assertThat(fetches.get()).isEqualTo(1);          // 探针失败不阻塞：维持近似口径
    }
}
