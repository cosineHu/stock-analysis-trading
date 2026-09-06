package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.KlineRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票13 S2：dump Parquet（契约 schema）→ KlineRow 归一。
 * date_ms 按北京墙钟折算交易日；volume/turnover null 保留不补零。
 */
class MarketDumpParquetReaderTest {

    @TempDir
    Path dir;

    @Test
    void readsDumpContractSchemaAndNormalizes() throws Exception {
        Path file = dir.resolve("daily-k.parquet");
        DumpTestFixtures.write(file, List.of(
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 5), 1480.0, 1510.5, 1477.1, 1501.2, 5138300.0, 7.68e9),
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 6), 1490.0, 1515.0, 1485.0, 1505.0, null, null),
                new KlineRow("000001.SZ", LocalDate.of(2026, 1, 5), 10.1, 10.5, 10.0, 10.4, 900000.0, 9.3e8),
                new KlineRow("300750.SZ", LocalDate.of(2026, 1, 7), 250.0, 255.0, 248.0, 253.0, 1.2e6, 3.0e8)));

        List<KlineRow> rows = new MarketDumpParquetReader().readAll(file);

        assertThat(rows).hasSize(4);
        KlineRow first = rows.get(0);
        assertThat(first.symbol()).isEqualTo("600519.SH");
        assertThat(first.date()).isEqualTo(LocalDate.of(2026, 1, 5));
        assertThat(first.open()).isEqualTo(1480.0);
        assertThat(first.close()).isEqualTo(1501.2);
        assertThat(first.volume()).isEqualTo(5138300.0);
        assertThat(first.amount()).isEqualTo(7.68e9);
        // null 保留：未披露的 volume/turnover 不补零
        KlineRow nullRow = rows.stream()
                .filter(r -> r.date().equals(LocalDate.of(2026, 1, 6))).findFirst().orElseThrow();
        assertThat(nullRow.volume()).isNull();
        assertThat(nullRow.amount()).isNull();
        // 深市标的归一
        assertThat(rows).extracting(KlineRow::symbol).contains("300750.SZ");
    }

    @Test
    void forEachStreamsEveryRowExactlyOnce() throws Exception {
        Path file = dir.resolve("small.parquet");
        DumpTestFixtures.write(file, List.of(
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 5), 1, 2, 0.5, 1.5, 10.0, 100.0),
                new KlineRow("000001.SZ", LocalDate.of(2026, 1, 6), 1, 2, 0.5, 1.5, 10.0, 100.0)));

        AtomicInteger count = new AtomicInteger();
        new MarketDumpParquetReader().forEach(file, r -> {
            count.incrementAndGet();
            assertThat(r.symbol()).isNotNull();
        });
        assertThat(count.get()).isEqualTo(2);
    }
}
