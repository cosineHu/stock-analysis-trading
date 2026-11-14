package com.cosine.stock.app.kline.executor;

import java.time.LocalDate;
import java.util.List;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * ETF enriched 更新（checkpoint §三十五）：前复权因子生效（除权日历史价改写）/
 * 停牌剔除 / 无 A股连板面（streaks 恒 0，上游 instruments=None 同语义）/
 * 无本地行情跳过不造数。全部直写 Parquet 回环（无网络）。
 */
class EtfEnrichedUpdateExeTest {

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate D1 = LocalDate.of(2026, 7, 8);
    static final LocalDate D2 = LocalDate.of(2026, 7, 9);
    static final LocalDate D3 = LocalDate.of(2026, 7, 10);   // 除权日

    private record Rig(EtfEnrichedUpdateExe exe, ParquetKlineRepository etfKline,
                       ParquetAdjFactorRepository etfFactors,
                       ParquetEnrichedRepository etfEnriched) {
    }

    private Rig rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetKlineRepository etfKline =
                new ParquetKlineRepository(props.getDir(), "kline_etf_daily");
        ParquetAdjFactorRepository etfFactors =
                new ParquetAdjFactorRepository(props.getDir(), "adj_factor_etf");
        ParquetEnrichedRepository etfEnriched =
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched");
        return new Rig(new EtfEnrichedUpdateExe(etfKline, etfFactors, etfEnriched),
                etfKline, etfFactors, etfEnriched);
    }

    private static KlineRow bar(String symbol, LocalDate date, double open, double close) {
        return new KlineRow(symbol, date, open, close * 1.01, close * 0.99,
                close, 1_000_000.0, close * 1_000_000.0);
    }

    @Test
    void forwardAdjustmentRewritesHistoryBeforeExDate() {
        Rig rig = rig();
        String symbol = "510300.SH";
        rig.etfKline().upsert(List.of(
                bar(symbol, D1, 4.0, 4.1),
                bar(symbol, D2, 4.1, 4.2),
                bar(symbol, D3, 4.2, 4.3)));
        // 除权日因子 0.5（分红/拆分压缩比）→ 之前的历史价 ×2，除权日当日不动
        rig.etfFactors().upsert(List.of(new AdjustmentFactor(symbol, D3, 0.5)));
        int rows = rig.exe().sync(List.of(symbol));
        assertThat(rows).isEqualTo(3);
        List<EnrichedRow> d1 = rig.etfEnriched().readPartitionAll(D1);
        assertThat(d1).hasSize(1);
        assertThat(d1.get(0).adjusted().close()).isEqualTo(8.2, within(1e-9));
        assertThat(d1.get(0).rawClose()).isEqualTo(4.1, within(1e-9));   // raw 列保留原值
        List<EnrichedRow> d3 = rig.etfEnriched().readPartitionAll(D3);
        assertThat(d3.get(0).adjusted().close()).isEqualTo(4.3, within(1e-9));
    }

    @Test
    void noLimitStreaksEvenForBigJumps() {
        // 末日跳涨 10%（A股口径即涨停形态）→ ETF 面无连板计数（恒 0，不套股票逻辑）
        Rig rig = rig();
        String symbol = "510500.SH";
        rig.etfKline().upsert(List.of(
                bar(symbol, D1, 6.0, 6.0),
                bar(symbol, D2, 6.6, 6.6)));
        int rows = rig.exe().sync(List.of(symbol));
        assertThat(rows).isEqualTo(2);
        EnrichedRow last = rig.etfEnriched().readPartitionAll(D2).get(0);
        assertThat(last.consecutiveLimitUps()).isZero();
        assertThat(last.consecutiveLimitDowns()).isZero();
    }

    @Test
    void haltedBarsExcluded() {
        Rig rig = rig();
        String symbol = "510180.SH";
        KlineRow halted = new KlineRow(symbol, D1, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        rig.etfKline().upsert(List.of(halted, bar(symbol, D2, 5.0, 5.1)));
        int rows = rig.exe().sync(List.of(symbol));
        assertThat(rows).isEqualTo(1);
        assertThat(rig.etfEnriched().readPartitionAll(D1)).isEmpty();
        assertThat(rig.etfEnriched().readPartitionAll(D2)).hasSize(1);
    }

    @Test
    void unknownSymbolYieldsZeroWithoutFabrication() {
        Rig rig = rig();
        assertThat(rig.exe().sync(List.of("512999.SH"))).isZero();
        assertThat(rig.etfEnriched().partitionDatesDesc()).isEmpty();
    }
}
