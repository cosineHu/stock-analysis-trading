package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M2-04 S2：kline_daily_enriched Parquet 落盘/直读。
 * 布局与 TSP 完全同构（kline_daily_enriched/date=YYYY-MM-DD/part.parquet、
 * 15 列 ENRICHED_STORAGE_COLS 同序）：
 * 1) 写→读回环（分区 merge 去重 + 原子替换）；
 * 2) 直读真实 TSP enriched 分区（assumeTrue 保护，互证直读）。
 */
class ParquetEnrichedRepositoryTest {

    static final Path REAL_TSP_ENRICHED =
            Paths.get("D:/MyCode/PycharmProjects/tick-stock-panel/data/kline_daily_enriched");

    @TempDir
    Path dataDir;

    /** 组装 15 列行：raw=adj（无复权场景），turnover_rate/quote_ts 未接线保持 null。 */
    static EnrichedRow enriched(String symbol, LocalDate date, double close, Double volume,
                                int limitUps) {
        KlineRow kline = new KlineRow(symbol, date, close - 1, close + 1, close - 2, close,
                volume, volume == null ? null : volume * 100);
        return EnrichedRow.builder(kline, kline).streaks(new LimitStreak(limitUps, 0)).build();
    }

    @Test
    void roundTripWriteReadWithTspLayout() {
        ParquetEnrichedRepository repo = new ParquetEnrichedRepository(dataDir.toString());
        repo.upsert(List.of(
                enriched("600519.SH", LocalDate.of(2026, 1, 5), 1501.2, 51383.0, 2),
                enriched("600519.SH", LocalDate.of(2026, 1, 6), 1503.0, null, 0),
                enriched("000001.SZ", LocalDate.of(2026, 1, 5), 10.4, 1000.0, 0)));

        // TSP 布局锚点：date= 分区 + part.parquet 文件名
        Path part = dataDir.resolve("kline_daily_enriched/date=2026-01-05/part.parquet");
        assertThat(part).exists();

        List<EnrichedRow> rows = repo.readDaily("600519.SH", 10);
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(EnrichedRow::date).isSorted().containsExactly(
                LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 6));
        // 15 列语义回读：前复权 OHLC + raw 保留 + 连板计数 + 未接线列 null 不补零
        assertThat(rows.get(0).close()).isEqualTo(1501.2);
        assertThat(rows.get(0).rawClose()).isEqualTo(1501.2);
        assertThat(rows.get(0).consecutiveLimitUps()).isEqualTo(2);
        assertThat(rows.get(0).turnoverRate()).isNull();
        assertThat(rows.get(0).quoteTs()).isNull();
        assertThat(rows.get(1).volume()).isNull();
        assertThat(rows.get(1).amount()).isNull();
        // 其它标的过滤
        assertThat(repo.readDaily("000001.SZ", 10)).hasSize(1);
    }

    @Test
    void upsertDedupesBySymbolAndDateIncomingWins() {
        ParquetEnrichedRepository repo = new ParquetEnrichedRepository(dataDir.toString());
        repo.upsert(List.of(enriched("600519.SH", LocalDate.of(2026, 1, 5), 1501.2, 1.0, 1)));
        repo.upsert(List.of(enriched("600519.SH", LocalDate.of(2026, 1, 5), 1502.0, 2.0, 3)));

        List<EnrichedRow> rows = repo.readDaily("600519.SH", 10);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).close()).isEqualTo(1502.0);
        assertThat(rows.get(0).consecutiveLimitUps()).isEqualTo(3);
    }

    @Test
    void daysWindowTakesMostRecentPartitionsAndRangeFilters() {
        ParquetEnrichedRepository repo = new ParquetEnrichedRepository(dataDir.toString());
        repo.upsert(List.of(
                enriched("600519.SH", LocalDate.of(2026, 1, 1), 1.0, 1.0, 0),
                enriched("600519.SH", LocalDate.of(2026, 1, 2), 2.0, 1.0, 0),
                enriched("600519.SH", LocalDate.of(2026, 1, 3), 3.0, 1.0, 0)));

        assertThat(repo.readDaily("600519.SH", 2))
                .extracting(EnrichedRow::date)
                .containsExactly(LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3));
        assertThat(repo.readDaily("600519.SH",
                        LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3)))
                .extracting(EnrichedRow::date)
                .containsExactly(LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3));
    }

    @Test
    void partitionListingAndReadPartitionAll() {
        ParquetEnrichedRepository repo = new ParquetEnrichedRepository(dataDir.toString());
        assertThat(repo.latestPartitionDate()).isNull();
        assertThat(repo.partitionDatesDesc()).isEmpty();

        repo.upsert(List.of(
                enriched("600519.SH", LocalDate.of(2026, 1, 2), 1.0, 1.0, 0),
                enriched("600519.SH", LocalDate.of(2026, 1, 5), 2.0, 1.0, 0),
                enriched("000001.SZ", LocalDate.of(2026, 1, 5), 2.0, 1.0, 0)));

        assertThat(repo.latestPartitionDate()).isEqualTo(LocalDate.of(2026, 1, 5));
        assertThat(repo.partitionDatesDesc()).containsExactly(
                LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 2));
        assertThat(repo.readPartitionAll(LocalDate.of(2026, 1, 5))).hasSize(2);
        assertThat(repo.readPartitionAll(LocalDate.of(2026, 1, 2))).hasSize(1);
    }

    /** AC2：真实 TSP enriched 分区直读（本机有该目录才执行；布局/schema 互证）。 */
    @Test
    void readsRealTspEnrichedPartitionsDirectly() {
        Assumptions.assumeTrue(Files.isDirectory(REAL_TSP_ENRICHED),
                "real TSP enriched dir not present: " + REAL_TSP_ENRICHED);

        ParquetEnrichedRepository repo =
                new ParquetEnrichedRepository(REAL_TSP_ENRICHED.getParent().toString());
        List<LocalDate> partitions = repo.partitionDatesDesc();
        assertThat(partitions).isNotEmpty();

        List<EnrichedRow> rows = repo.readPartitionAll(partitions.get(0));
        assertThat(rows).isNotEmpty();
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.symbol()).isNotBlank();
            assertThat(r.date()).isEqualTo(partitions.get(0));
            assertThat(r.close()).isPositive();
            assertThat(r.rawClose()).isPositive();
            assertThat(r.consecutiveLimitUps()).isGreaterThanOrEqualTo(0);
            assertThat(r.consecutiveLimitDowns()).isGreaterThanOrEqualTo(0);
        });

        List<EnrichedRow> moutai = repo.readDaily("600519.SH", 5);
        assertThat(moutai).isNotEmpty();
        assertThat(moutai).allSatisfy(r -> assertThat(r.symbol()).isEqualTo("600519.SH"));
        assertThat(moutai).extracting(EnrichedRow::date).isSorted();
    }
}
