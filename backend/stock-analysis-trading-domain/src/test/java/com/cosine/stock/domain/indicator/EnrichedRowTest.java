package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;

import java.time.LocalDate;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * enriched 落盘 15 列 writer 侧模型（票 M2-02）：
 * raw + 前复权 + 计算列（本票接线：直通列 + 连板/连跌；turnover_rate/quote_ts 随后续票）。
 * 列集与列序 = TSP pipeline.ENRICHED_STORAGE_COLS（15 列）。
 */
class EnrichedRowTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);

    @Test
    void builderWiresRawAdjustedAndStreaks() {
        KlineRow raw = new KlineRow("600519.SH", D0, 1000, 1010, 990, 1005, 20000.0, 2.01e7);
        KlineRow adjusted = new KlineRow("600519.SH", D0, 500, 505, 495, 502.5, 20000.0, 2.01e7);

        EnrichedRow row = EnrichedRow.builder(raw, adjusted)
                .streaks(new LimitStreak(3, 0))
                .build();

        assertThat(row.symbol()).isEqualTo("600519.SH");
        assertThat(row.date()).isEqualTo(D0);
        // OHLC = 前复权价
        assertThat(row.open()).isEqualTo(500.0);
        assertThat(row.high()).isEqualTo(505.0);
        assertThat(row.low()).isEqualTo(495.0);
        assertThat(row.close()).isEqualTo(502.5);
        // volume/amount 直通
        assertThat(row.volume()).isEqualTo(20000.0);
        assertThat(row.amount()).isEqualTo(2.01e7);
        // raw_* 保留未复权原值
        assertThat(row.rawClose()).isEqualTo(1005.0);
        assertThat(row.rawHigh()).isEqualTo(1010.0);
        assertThat(row.rawLow()).isEqualTo(990.0);
        // 连板/连跌计数
        assertThat(row.consecutiveLimitUps()).isEqualTo(3);
        assertThat(row.consecutiveLimitDowns()).isZero();
        // 本票未接线列显式 null（turnover_rate 需当时流通股本；quote_ts 盘后回填）
        assertThat(row.turnoverRate()).isNull();
        assertThat(row.quoteTs()).isNull();
    }

    @Test
    void nullVolumePassesThroughAsNull() {
        KlineRow raw = new KlineRow("600519.SH", D0, 10, 10, 10, 10, null, null);
        KlineRow adjusted = new KlineRow("600519.SH", D0, 5, 5, 5, 5, null, null);

        EnrichedRow row = EnrichedRow.builder(raw, adjusted).build();

        assertThat(row.volume()).isNull();
        assertThat(row.amount()).isNull();
        assertThat(row.consecutiveLimitUps()).isZero();
        assertThat(row.consecutiveLimitDowns()).isZero();
    }

    @Test
    void requiresSameSymbolAndDateForRawAndAdjusted() {
        KlineRow raw = new KlineRow("600519.SH", D0, 10, 10, 10, 10, 1.0, 1.0);
        KlineRow adjusted = new KlineRow("000001.SZ", D0, 5, 5, 5, 5, 1.0, 1.0);
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> EnrichedRow.builder(raw, adjusted));
    }
}
