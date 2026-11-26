package com.cosine.stock.app.watchlist;

import com.cosine.stock.app.realtime.executor.QuoteFreshness;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.SnapshotQuote;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 报价行新鲜度接线锁（M148）：/api/watchlist/quotes 的两种行都必须带
 * {@code quote_freshness} 自述——快照行按 quote_ts 判（可能 live/delayed），
 * 日线兜底行恒 historical（上游 prepared_daily 同判：日期是今天也不是实时行情）。
 */
class WatchlistQuoteShapeFreshnessTest {

    private static final ZonedDateTime NOW = ZonedDateTime.of(
            LocalDate.of(2026, 11, 27), LocalTime.of(10, 0), MarketSessions.CN_TZ);

    private static QuoteFreshness freshness() {
        return new QuoteFreshness(NOW, true, true, false, 10);
    }

    @Test
    void snapshotRowCarriesLiveFreshness() {
        SnapshotQuote quote = new SnapshotQuote("600519.SH", "贵州茅台", 1500.0, 1480.0,
                1490.0, 1510.0, 1485.0, 1000.0, 1.5e6, 1.35,
                NOW.minusSeconds(5).toInstant().toEpochMilli());

        Map<String, Object> row = WatchlistQuoteQryExe.shape(quote, freshness());

        assertThat(row.get("price")).isEqualTo(1500.0);
        @SuppressWarnings("unchecked")
        Map<String, Object> extra = (Map<String, Object>) row.get("quote_freshness");
        assertThat(extra).isNotNull();
        assertThat(extra.get("state")).isEqualTo(QuoteFreshness.LIVE);
        assertThat(extra.get("data_date")).isEqualTo("2026-11-27");
        assertThat(extra.get("quote_ts")).isEqualTo(quote.epochMillis());
    }

    @Test
    void dailyFallbackRowIsHistoricalEvenWhenDatedToday() {
        LocalDate today = NOW.toLocalDate();
        List<EnrichedRow> rows = List.of(
                new EnrichedRow("600519.SH", today.minusDays(1), 10, 10, 10, 10,
                        1.0, 1.0, 10, 10, 10, null, 0L, 0L, null),
                new EnrichedRow("600519.SH", today, 11, 11, 11, 11,
                        1.0, 1.0, 11, 11, 11, null, 0L, 0L, null));

        Map<String, Object> row = WatchlistQuoteQryExe.dailyShape("600519.SH", rows, freshness());

        assertThat(row.get("source")).isEqualTo("daily");
        @SuppressWarnings("unchecked")
        Map<String, Object> extra = (Map<String, Object>) row.get("quote_freshness");
        assertThat(extra).isNotNull();
        assertThat(extra.get("state")).isEqualTo(QuoteFreshness.HISTORICAL);
        assertThat(extra.get("data_date")).isEqualTo(today.toString());
        assertThat(extra.get("quote_ts")).isNull();
    }
}
