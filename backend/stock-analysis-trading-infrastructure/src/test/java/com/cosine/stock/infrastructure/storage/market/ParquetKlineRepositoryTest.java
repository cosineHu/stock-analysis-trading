package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.KlineRow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票10 S2：Parquet 落盘/直读。
 * 1) 写→读回环（TSP 兼容布局 + 去重覆盖）；
 * 2) 直读真实 TSP 数据目录的两个 date= 分区（布局兼容的直接证明，
 *    本机无该目录时跳过，S1 有带真实拷贝的全链路验证）。
 */
class ParquetKlineRepositoryTest {

    static final Path REAL_TSP_DATA = Paths.get("D:/MyCode/PycharmProjects/tick-stock-panel/data/kline_daily");

    @TempDir
    Path dataDir;

    KlineRow row(String symbol, LocalDate date, double close, Double volume) {
        return new KlineRow(symbol, date, 1.0, 2.0, 0.5, close, volume, volume == null ? null : volume * 100);
    }

    @Test
    void roundTripWriteReadWithTspLayout() {
        ParquetKlineRepository repo = new ParquetKlineRepository(dataDir.toString());
        repo.upsert(List.of(
                row("600519.SH", LocalDate.of(2026, 1, 5), 1501.2, 51383.0),
                row("600519.SH", LocalDate.of(2026, 1, 6), 1499.0, null),
                row("000001.SZ", LocalDate.of(2026, 1, 5), 10.4, 1000.0)));

        Path part = dataDir.resolve("kline_daily/date=2026-01-05/part.parquet");
        assertThat(part).exists();

        List<KlineRow> rows = repo.readDaily("600519.SH", 10);
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(KlineRow::date).isSorted().containsExactly(
                LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 6));
        // null 保留不补零
        assertThat(rows.get(1).volume()).isNull();
        assertThat(rows.get(1).amount()).isNull();
        // 其它标的过滤
        assertThat(repo.readDaily("000001.SZ", 10)).hasSize(1);
    }

    @Test
    void batchLatestCloseScansNewestPartitionAndIgnoresUnrequestedSymbols() {
        ParquetKlineRepository repo = new ParquetKlineRepository(dataDir.toString());
        repo.upsert(List.of(
                row("600519.SH", LocalDate.of(2026, 1, 5), 1_500.0, 1.0),
                row("000001.SZ", LocalDate.of(2026, 1, 5), 10.0, 1.0)));
        repo.upsert(List.of(row("600519.SH", LocalDate.of(2026, 1, 6), 1_510.0, 1.0)));

        assertThat(repo.readLatestCloseBySymbol(java.util.Set.of("600519.SH", "000001.SZ", "300750.SZ")))
                .containsEntry("600519.SH", 1_510.0)
                .containsEntry("000001.SZ", 10.0)
                .doesNotContainKey("300750.SZ");
    }

    @Test
    void batchLatestCloseSkipsInvalidNewestClosesAndFallsBackToOlderValidClose() {
        ParquetKlineRepository repo = new ParquetKlineRepository(dataDir.toString());
        repo.upsert(List.of(
                row("600519.SH", LocalDate.of(2026, 1, 5), 1_500.0, 1.0),
                row("000001.SZ", LocalDate.of(2026, 1, 5), 10.0, 1.0)));
        repo.upsert(List.of(
                row("600519.SH", LocalDate.of(2026, 1, 6), 0.0, 1.0),
                row("000001.SZ", LocalDate.of(2026, 1, 6), Double.NaN, 1.0)));

        assertThat(repo.readLatestCloseBySymbol(java.util.Set.of("600519.SH", "000001.SZ")))
                .containsEntry("600519.SH", 1_500.0)
                .containsEntry("000001.SZ", 10.0);
    }

    @Test
    void concurrentUpsertsFromSeparateRepositoryInstancesKeepAllSymbols() throws Exception {
        LocalDate date = LocalDate.of(2026, 1, 5);
        int writers = 8;
        CountDownLatch ready = new CountDownLatch(writers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        List<Future<Integer>> futures = new java.util.ArrayList<>();
        List<String> symbols = java.util.stream.IntStream.range(0, writers)
                .mapToObj(i -> String.format("%06d.SZ", i + 1)).toList();
        try {
            for (String symbol : symbols) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return new ParquetKlineRepository(dataDir.toString())
                            .upsert(List.of(row(symbol, date, 10.0, 1.0)));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Integer> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(new ParquetKlineRepository(dataDir.toString()).readPartitionAll(date))
                .extracting(KlineRow::symbol)
                .containsExactlyInAnyOrderElementsOf(symbols);
    }

    @Test
    void upsertDedupesBySymbolAndDate() {
        ParquetKlineRepository repo = new ParquetKlineRepository(dataDir.toString());
        repo.upsert(List.of(row("600519.SH", LocalDate.of(2026, 1, 5), 1501.2, 1.0)));
        repo.upsert(List.of(row("600519.SH", LocalDate.of(2026, 1, 5), 1510.0, 2.0)));

        List<KlineRow> rows = repo.readDaily("600519.SH", 10);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).close()).isEqualTo(1510.0);
        assertThat(rows.get(0).volume()).isEqualTo(2.0);
    }

    @Test
    void daysWindowTakesMostRecentPartitions() {
        ParquetKlineRepository repo = new ParquetKlineRepository(dataDir.toString());
        repo.upsert(List.of(
                row("600519.SH", LocalDate.of(2026, 1, 1), 1.0, 1.0),
                row("600519.SH", LocalDate.of(2026, 1, 2), 2.0, 1.0),
                row("600519.SH", LocalDate.of(2026, 1, 3), 3.0, 1.0)));

        assertThat(repo.readDaily("600519.SH", 2))
                .extracting(KlineRow::date)
                .containsExactly(LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3));

        assertThat(repo.readDaily("600519.SH",
                        LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3)))
                .extracting(KlineRow::date)
                .containsExactly(LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3));
    }

    @Test
    void upsertKeepingExistingDoesNotClobberLocalNewerRowsAndIsIdempotent() {
        ParquetKlineRepository repo = new ParquetKlineRepository(dataDir.toString());
        // 本地已有（假想来自更及时的 TickFlow 增量），close 与 dump 不同
        repo.upsert(List.of(row("600519.SH", LocalDate.of(2026, 1, 5), 1502.5, 9.9)));

        // dump 导入：同键旧值 + 新键新行
        repo.upsertKeepingExisting(List.of(
                row("600519.SH", LocalDate.of(2026, 1, 5), 1499.0, 1.0),
                row("600519.SH", LocalDate.of(2026, 1, 6), 1500.0, 2.0)));
        // 重复导入同一 dump：仍不产生重复行、不覆盖
        repo.upsertKeepingExisting(List.of(
                row("600519.SH", LocalDate.of(2026, 1, 5), 1499.0, 1.0),
                row("600519.SH", LocalDate.of(2026, 1, 6), 1500.0, 2.0)));

        List<KlineRow> rows = repo.readDaily("600519.SH", 10);
        assertThat(rows).hasSize(2);
        // 已有行（更新的修订）不被旧 dump 覆盖
        assertThat(rows.get(0).date()).isEqualTo(LocalDate.of(2026, 1, 5));
        assertThat(rows.get(0).close()).isEqualTo(1502.5);
        assertThat(rows.get(0).volume()).isEqualTo(9.9);
        // dump 独有的新日期正常插入
        assertThat(rows.get(1).date()).isEqualTo(LocalDate.of(2026, 1, 6));
        assertThat(rows.get(1).close()).isEqualTo(1500.0);
    }

    @Test
    void latestPartitionDateReflectsNewestDatePartition() {
        ParquetKlineRepository repo = new ParquetKlineRepository(dataDir.toString());
        assertThat(repo.latestPartitionDate()).isNull();

        repo.upsert(List.of(
                row("600519.SH", LocalDate.of(2026, 1, 2), 1.0, 1.0),
                row("600519.SH", LocalDate.of(2026, 1, 5), 2.0, 1.0)));

        assertThat(repo.latestPartitionDate()).isEqualTo(LocalDate.of(2026, 1, 5));
    }

    @Test
    void readsRealTspPartitionsDirectly() throws Exception {
        Assumptions.assumeTrue(Files.isDirectory(REAL_TSP_DATA),
                "real TSP data dir not present: " + REAL_TSP_DATA);

        ParquetKlineRepository repo = new ParquetKlineRepository(REAL_TSP_DATA.getParent().toString());
        List<KlineRow> rows = repo.readDaily("600519.SH", 5);

        assertThat(rows).isNotEmpty();
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.symbol()).isEqualTo("600519.SH");
            assertThat(r.date()).isNotNull();
            assertThat(r.close()).isPositive();
        });
        assertThat(rows).extracting(KlineRow::date).isSorted();
        try (Stream<Path> partitions = Files.list(REAL_TSP_DATA)) {
            assertThat(rows.size()).isLessThanOrEqualTo((int) partitions.count());
        }
    }
}
