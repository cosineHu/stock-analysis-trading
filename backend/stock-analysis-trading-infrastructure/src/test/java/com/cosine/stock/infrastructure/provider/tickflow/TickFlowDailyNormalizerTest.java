package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.KlineRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TickFlowDailyNormalizerTest {

    static final ObjectMapper JSON = new ObjectMapper();

    /**
     * timestamp 毫秒 → 北京墙钟交易日。
     * 2026-01-05 15:00 北京 = 07:00 UTC → ts=1767596400000 → 交易日 2026-01-05。
     * 同一 UTC 时刻的 2026-01-06 03:00 北京凌晨盘后也归 2026-01-06。
     */
    @Test
    void convertsTimestampsToBeijingTradeDates() throws Exception {
        String raw = """
                {"600519.SH": {"timestamp": [1767596400000],
                  "open": [1480.0], "high": [1510.5], "low": [1477.1], "close": [1501.2],
                  "volume": [51383.0], "amount": [7682100000.0]}}
                """;
        List<KlineRow> rows = new TickFlowDailyNormalizer().normalize(JSON.readTree(raw));

        assertThat(rows).hasSize(1);
        KlineRow row = rows.get(0);
        assertThat(row.symbol()).isEqualTo("600519.SH");
        assertThat(row.date()).isEqualTo(LocalDate.of(2026, 1, 5));
        assertThat(row.open()).isEqualTo(1480.0);
        assertThat(row.close()).isEqualTo(1501.2);
        assertThat(row.volume()).isEqualTo(51383.0);
        assertThat(row.amount()).isEqualTo(7682100000.0);
    }

    @Test
    void nullsPreservedNotZeroFilled() throws Exception {
        // volume 数组缺失；amount 数组存在但第 2 个元素为 null
        String raw = """
                {"000001.SZ": {"timestamp": [1767596400000, 1767685200000],
                  "open": [10.0, 10.2], "high": [10.5, 10.6], "low": [9.9, 10.1], "close": [10.4, 10.5],
                  "amount": [1000.0, null]}}
                """;
        List<KlineRow> rows = new TickFlowDailyNormalizer().normalize(JSON.readTree(raw));

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).volume()).isNull();
        assertThat(rows.get(0).amount()).isEqualTo(1000.0);
        assertThat(rows.get(1).volume()).isNull();
        assertThat(rows.get(1).amount()).isNull();
    }

    @Test
    void normalizesSymbolToThscodeAndSortsByDate() throws Exception {
        String raw = """
                {"300750": {"timestamp": [1767685200000, 1767596400000],
                  "open": [1, 1], "high": [1, 1], "low": [1, 1], "close": [1, 1]}}
                """;
        List<KlineRow> rows = new TickFlowDailyNormalizer().normalize(JSON.readTree(raw));
        assertThat(rows).extracting(KlineRow::symbol).containsOnly("300750.SZ");
        assertThat(rows).extracting(KlineRow::date).isSorted();
    }

    @Test
    void emptyDataYieldsEmptyList() throws Exception {
        assertThat(new TickFlowDailyNormalizer().normalize(JSON.readTree("{}"))).isEmpty();
        assertThat(new TickFlowDailyNormalizer().normalize(null)).isEmpty();
        assertThat(Instant.parse("2026-01-05T07:00:00Z").toEpochMilli()).isEqualTo(1767596400000L);
    }
}
