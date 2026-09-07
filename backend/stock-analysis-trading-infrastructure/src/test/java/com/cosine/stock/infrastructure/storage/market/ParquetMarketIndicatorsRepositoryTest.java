package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.indicator.MarketIndicators;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M2-05 S3：market_indicators Parquet 落盘/读回。
 * 布局 {dataDir}/market_indicators/date=YYYY-MM-DD/part.parquet（每日分区单行，
 * hive 风格与 enriched 仓储同款；本组指标为本项目原创，无 TSP 布局互证义务）：
 * 1) 写→读回环（18 列语义，null 不补零）；2) 同日重算覆盖（upsert 幂等）；
 * 3) readLatest（as-of 上限）/ readRange 区间升序；4) 空目录优雅空读。
 */
class ParquetMarketIndicatorsRepositoryTest {

    static final LocalDate D1 = LocalDate.of(2026, 6, 29);
    static final LocalDate D2 = LocalDate.of(2026, 6, 30);

    @TempDir
    Path dataDir;

    static MarketIndicators sample(double temperature, Double index) {
        return new MarketIndicators(
                new MarketIndicators.Breadth(2, 1, 1, 0, 0.5, 0.5, 0.0, 2, 2),
                new MarketIndicators.Concentration(1.0, 1300.0 / 2400.0),
                new MarketIndicators.Temperature(0.0, 100.0, 60.0, 5.0, temperature),
                index);
    }

    @Test
    void roundTripWriteReadWithDailyPartitionLayout() {
        ParquetMarketIndicatorsRepository repo =
                new ParquetMarketIndicatorsRepository(dataDir.toString());
        repo.upsert(D2, sample(41.25, 1077.0833));
        repo.upsert(D1, sample(0.0, 1000.0));

        // 布局锚点：date= 分区 + part.parquet 文件名（每日单行）
        assertThat(dataDir.resolve("market_indicators/date=2026-06-30/part.parquet")).exists();
        assertThat(dataDir.resolve("market_indicators/date=2026-06-29/part.parquet")).exists();

        List<ParquetMarketIndicatorsRepository.DatedIndicators> all =
                repo.readRange(D1, D2);
        assertThat(all).hasSize(2);
        assertThat(all).extracting(ParquetMarketIndicatorsRepository.DatedIndicators::date)
                .containsExactly(D1, D2);   // 升序

        MarketIndicators m = all.get(1).indicators();
        assertThat(m.breadth().total()).isEqualTo(2);
        assertThat(m.breadth().aboveMa5Count()).isEqualTo(1);
        assertThat(m.breadth().aboveMa5Ratio()).isEqualTo(0.5);
        assertThat(m.breadth().aboveMa60Count()).isZero();
        assertThat(m.breadth().aboveMa60Ratio()).isEqualTo(0.0);
        assertThat(m.breadth().advancingCount()).isEqualTo(2);
        assertThat(m.breadth().changeKnownCount()).isEqualTo(2);
        assertThat(m.concentration().top10PctGainShare()).isEqualTo(1.0);
        assertThat(m.concentration().top10AmountShare()).isCloseTo(1300.0 / 2400.0,
                org.assertj.core.data.Offset.offset(1e-12));
        assertThat(m.temperature().trendBreadthScore()).isZero();
        assertThat(m.temperature().advanceParticipationScore()).isEqualTo(100.0);
        assertThat(m.temperature().liquidityScore()).isEqualTo(60.0);
        assertThat(m.temperature().speculationScore()).isEqualTo(5.0);
        assertThat(m.temperature().score()).isEqualTo(41.25);
        assertThat(m.activeMarketIndex()).isCloseTo(1077.0833,
                org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void nullableColumnsRoundTripAsNullNotNullZero() {
        ParquetMarketIndicatorsRepository repo =
                new ParquetMarketIndicatorsRepository(dataDir.toString());
        repo.upsert(D1, MarketIndicators.empty());

        MarketIndicators m = repo.readLatest(null).orElseThrow().indicators();
        assertThat(m.breadth().total()).isZero();
        assertThat(m.breadth().aboveMa5Ratio()).isNull();
        assertThat(m.concentration().top10PctGainShare()).isNull();
        assertThat(m.temperature().score()).isNull();
        assertThat(m.activeMarketIndex()).isNull();
    }

    @Test
    void sameDayRecomputeOverwritesPartitionIdempotently() {
        ParquetMarketIndicatorsRepository repo =
                new ParquetMarketIndicatorsRepository(dataDir.toString());
        repo.upsert(D2, sample(41.25, 1000.0));
        repo.upsert(D2, sample(37.5, 1077.0));   // 同日重算（新权重）：覆盖不重复

        List<ParquetMarketIndicatorsRepository.DatedIndicators> rows = repo.readRange(null, null);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).indicators().temperature().score()).isEqualTo(37.5);
        assertThat(rows.get(0).indicators().activeMarketIndex()).isEqualTo(1077.0);
    }

    @Test
    void readLatestHonorsAsOfUpperBound() {
        ParquetMarketIndicatorsRepository repo =
                new ParquetMarketIndicatorsRepository(dataDir.toString());
        assertThat(repo.readLatest(null)).isEmpty();

        repo.upsert(D1, sample(0.0, 1000.0));
        repo.upsert(D2, sample(41.25, 1077.0));

        assertThat(repo.readLatest(null)).map(
                        ParquetMarketIndicatorsRepository.DatedIndicators::date)
                .contains(D2);
        assertThat(repo.readLatest(D1)).map(
                        ParquetMarketIndicatorsRepository.DatedIndicators::date)
                .contains(D1);
        assertThat(repo.readLatest(D1.minusDays(1))).isEmpty();
    }

    @Test
    void readRangeFiltersInclusiveBounds() {
        ParquetMarketIndicatorsRepository repo =
                new ParquetMarketIndicatorsRepository(dataDir.toString());
        repo.upsert(D1, sample(0.0, 1000.0));
        repo.upsert(D2, sample(41.25, 1077.0));
        repo.upsert(D2.plusDays(1), sample(50.0, 1100.0));

        assertThat(repo.readRange(D1, D2))
                .extracting(ParquetMarketIndicatorsRepository.DatedIndicators::date)
                .containsExactly(D1, D2);
        assertThat(repo.readRange(D2, D2))
                .extracting(ParquetMarketIndicatorsRepository.DatedIndicators::date)
                .containsExactly(D2);
        assertThat(repo.readRange(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 2)))
                .isEmpty();
    }
}
