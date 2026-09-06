package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票14 S2：adj_factor 存储 TSP 兼容布局（{dir}/adj_factor/all.parquet，
 * symbol/trade_date/ex_factor）回环 + 同键合并（incoming 胜）。
 */
class ParquetAdjFactorRepositoryTest {

    @TempDir
    Path dataDir;

    @Test
    void roundTripTspLayoutSingleFile() {
        ParquetAdjFactorRepository repo = new ParquetAdjFactorRepository(dataDir.toString());
        repo.upsert(List.of(
                new AdjustmentFactor("600519.SH", LocalDate.of(2026, 6, 10), 1.3071895424836601),
                new AdjustmentFactor("000001.SZ", LocalDate.of(2025, 7, 1), 0.95)));
        assertThat(dataDir.resolve("adj_factor").resolve("all.parquet")).exists();

        List<AdjustmentFactor> all = repo.readAll();
        assertThat(all).hasSize(2);
        assertThat(all).containsExactly(
                new AdjustmentFactor("000001.SZ", LocalDate.of(2025, 7, 1), 0.95),
                new AdjustmentFactor("600519.SH", LocalDate.of(2026, 6, 10), 1.3071895424836601));
    }

    @Test
    void upsertMergesByKeyIncomingWins() {
        ParquetAdjFactorRepository repo = new ParquetAdjFactorRepository(dataDir.toString());
        repo.upsert(List.of(
                new AdjustmentFactor("600519.SH", LocalDate.of(2026, 6, 10), 1.3),
                new AdjustmentFactor("000001.SZ", LocalDate.of(2025, 7, 1), 0.95)));
        int rows = repo.upsert(List.of(
                new AdjustmentFactor("600519.SH", LocalDate.of(2026, 6, 10), 1.3072),   // 覆盖
                new AdjustmentFactor("300750.SZ", LocalDate.of(2026, 1, 5), 1.1)));     // 新键
        assertThat(rows).isEqualTo(3);
        assertThat(repo.read("600519.SH")).containsExactly(
                new AdjustmentFactor("600519.SH", LocalDate.of(2026, 6, 10), 1.3072));
        assertThat(repo.readAll()).hasSize(3);
    }

    @Test
    void readEmptyWhenNoFile() {
        ParquetAdjFactorRepository repo = new ParquetAdjFactorRepository(dataDir.toString());
        assertThat(repo.readAll()).isEmpty();
        assertThat(repo.read("600519.SH")).isEmpty();
    }
}
