package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.MinuteKlineRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分钟K Parquet 仓库（票12）：布局 kline_minute/date=分区/part.parquet、
 * (symbol,ts_ms) 去重合并、null 语义回读。
 */
class ParquetMinuteKlineRepositoryTest {

    @TempDir
    Path dataDir;

    @Test
    void roundtripDayPartitionWithNullSemantics() {
        ParquetMinuteKlineRepository repo = new ParquetMinuteKlineRepository(dataDir.toString());
        repo.upsert(List.of(
                new MinuteKlineRow("600519.SH", LocalDateTime.of(2026, 1, 5, 9, 31),
                        null, 1487.0, 1485.0, 1486.0, 1200.0, 1789.0),
                new MinuteKlineRow("600519.SH", LocalDateTime.of(2026, 1, 5, 9, 32),
                        1488.0, 1490.0, 1487.0, 1489.0, 980.0, null),
                // 另一标的同分区共存
                new MinuteKlineRow("000001.SZ", LocalDateTime.of(2026, 1, 5, 9, 31),
                        10.1, 10.5, 10.0, 10.4, 900.0, 9.3e8)));

        assertThat(dataDir.resolve("kline_minute/date=2026-01-05/part.parquet")).exists();

        List<MinuteKlineRow> rows = repo.readDay("600519.SH", java.time.LocalDate.of(2026, 1, 5));
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).datetime()).isEqualTo(LocalDateTime.of(2026, 1, 5, 9, 31));
        assertThat(rows.get(0).open()).isNull();       // 未披露不补零
        assertThat(rows.get(1).amount()).isNull();
        assertThat(rows.get(1).close()).isEqualTo(1489.0);
        assertThat(repo.readDay("000001.SZ", java.time.LocalDate.of(2026, 1, 5))).hasSize(1);
    }

    @Test
    void upsertDedupesBySymbolAndTimestamp() {
        ParquetMinuteKlineRepository repo = new ParquetMinuteKlineRepository(dataDir.toString());
        LocalDateTime ts = LocalDateTime.of(2026, 1, 5, 9, 31);
        repo.upsert(List.of(new MinuteKlineRow("600519.SH", ts, 1480.0, 1488.0, 1479.0, 1485.0, 100.0, 150.0)));
        // 形成中最后一根被动态刷新：同 (symbol,ts) 覆盖而非追加
        repo.upsert(List.of(new MinuteKlineRow("600519.SH", ts, 1481.0, 1490.0, 1480.0, 1489.0, 200.0, 300.0)));

        List<MinuteKlineRow> rows = repo.readDay("600519.SH", java.time.LocalDate.of(2026, 1, 5));
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).close()).isEqualTo(1489.0);
        assertThat(rows.get(0).volume()).isEqualTo(200.0);
    }
}
