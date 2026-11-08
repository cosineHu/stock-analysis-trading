package com.cosine.stock.app.kline.executor;

import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M2-04：盘后管道 enriched 步骤（EnrichedUpdateExe）单元测试。
 * 全历史重算（连板递推状态正确性）→ 停牌过滤 → 前复权 → 15 列落盘；
 * 幂等（重跑同键覆盖不重复）；无行情标的跳过。
 */
class EnrichedUpdateExeTest {

    static final LocalDate D1 = LocalDate.of(2026, 1, 5);
    static final LocalDate D2 = LocalDate.of(2026, 1, 6);
    static final LocalDate D3 = LocalDate.of(2026, 1, 7);

    @TempDir
    Path dataDir;

    ParquetKlineRepository klineRepo;
    ParquetAdjFactorRepository adjRepo;
    ParquetEnrichedRepository enrichedRepo;
    EnrichedUpdateExe exe;

    @BeforeEach
    void setUp() {
        klineRepo = new ParquetKlineRepository(dataDir.toString());
        adjRepo = new ParquetAdjFactorRepository(dataDir.toString());
        enrichedRepo = new ParquetEnrichedRepository(dataDir.toString());
        exe = new EnrichedUpdateExe(klineRepo, adjRepo, enrichedRepo,
                new ParquetInstrumentsRepository(dataDir.toString()));
    }

    static KlineRow kline(String symbol, LocalDate date, double prev, double close) {
        return new KlineRow(symbol, date, prev, prev * 1.02, prev * 0.99, close, 1000.0, 1.0e7);
    }

    @Test
    void computesStreaksOverFullHistoryAndIsIdempotent() {
        // 主板 10% 口径连板：10.0 → 11.0 → 12.1（触板容差 0.005 内）
        klineRepo.upsert(List.of(
                kline("600519.SH", D1, 10.0, 10.0),
                kline("600519.SH", D2, 10.0, 11.0),
                kline("600519.SH", D3, 11.0, 12.1)));

        assertThat(exe.sync(List.of("600519.SH"))).isEqualTo(3);

        var rows = enrichedRepo.readDaily("600519.SH", 10);
        assertThat(rows).extracting(r -> r.consecutiveLimitUps())
                .containsExactly(0L, 1L, 2L);
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.consecutiveLimitDowns()).isZero();
            // 无复权因子：adjusted == raw 直通
            assertThat(r.close()).isEqualTo(r.rawClose());
            assertThat(r.turnoverRate()).isNull();
            assertThat(r.quoteTs()).isNull();
        });

        // 重跑幂等：同键覆盖，不产生重复行、值不变
        exe.sync(List.of("600519.SH"));
        assertThat(enrichedRepo.readDaily("600519.SH", 10))
                .hasSize(3)
                .extracting(r -> r.consecutiveLimitUps())
                .containsExactly(0L, 1L, 2L);
    }

    @Test
    void haltsExcludedAndForwardAdjustmentApplied() {
        klineRepo.upsert(List.of(
                kline("600519.SH", D1, 10.0, 10.0),
                // 停牌行（open=high=0）：指标与 enriched 均剔除（TSP filter_halt_days）
                new KlineRow("600519.SH", D2, 0.0, 0.0, 0.0, 10.0, 0.0, 0.0),
                kline("600519.SH", D3, 10.0, 10.5)));
        // 除权日 D3 ex_factor=2 → D3 之前的前复权价 = raw / 2
        adjRepo.upsert(List.of(new AdjustmentFactor("600519.SH", D3, 2.0)));

        exe.sync(List.of("600519.SH"));

        var rows = enrichedRepo.readDaily("600519.SH", 10);
        assertThat(rows).extracting(r -> r.date()).containsExactly(D1, D3);
        assertThat(rows.get(0).close()).isEqualTo(5.0);   // 前复权
        assertThat(rows.get(0).rawClose()).isEqualTo(10.0); // 未复权保留
        assertThat(rows.get(1).close()).isEqualTo(10.5);  // 除权日当天不再除
    }

    @Test
    void unknownSymbolsAreSkipped() {
        assertThat(exe.sync(List.of("600519.SH", "000001.SZ"))).isZero();
        assertThat(enrichedRepo.partitionDatesDesc()).isEmpty();
    }

    @Test
    void instrumentsListingDateGatesNoLimitWindow() {
        // 注册制创业板新股（listing_date 2020-08-25）：上市初期 5 个交易日无涨跌幅
        // → +20% 不计连板；窗口外恢复 20% 口径计板。instruments 维表经 upsert 注入。
        ParquetInstrumentsRepository instrumentsRepo =
                new ParquetInstrumentsRepository(dataDir.toString());
        instrumentsRepo.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "301001.SZ", "新股份", "301001", "SZ", "stock", "2020-08-25")));
        exe = new EnrichedUpdateExe(klineRepo, adjRepo, enrichedRepo, instrumentsRepo);
        LocalDate d0 = LocalDate.of(2020, 8, 25);
        klineRepo.upsert(List.of(
                kline("301001.SZ", d0, 10.0, 10.0),
                kline("301001.SZ", d0.plusDays(1), 10.0, 12.0),       // 窗口内 +20%：不计
                kline("301001.SZ", d0.plusDays(2), 12.0, 11.0),
                kline("301001.SZ", d0.plusDays(3), 11.0, 10.5),
                kline("301001.SZ", d0.plusDays(4), 10.5, 11.55),
                kline("301001.SZ", d0.plusDays(5), 11.55, 13.86)));   // 窗口外（rank 6）：恰触

        assertThat(exe.sync(List.of("301001.SZ"))).isEqualTo(6);
        assertThat(enrichedRepo.readDaily("301001.SZ", 10))
                .extracting(r -> r.consecutiveLimitUps())
                .containsExactly(0L, 0L, 0L, 0L, 0L, 1L);
    }
}
