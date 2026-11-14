package com.cosine.stock.app.data.executor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Data 页状态面板 etf 三表位真值（checkpoint §四十）：etf_daily（上游归一化形状
 * rows/earliest_date/latest_date/symbols_covered/trading_days，footer 口径；
 * §四十一 勘误对齐 vendor TableStats 读键）+ etf_enriched（个股
 * enrichedTable 同形）+ etf_instruments（rows/symbols/named 三键）；无数据 →
 * null 优雅降级；个股表位不受影响。
 */
class DataStatusQryExeEtfTablesTest {

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate D1 = LocalDate.of(2026, 7, 6);
    static final LocalDate D2 = LocalDate.of(2026, 7, 7);

    private record Rig(DataStatusQryExe exe, ParquetKlineRepository etfKline,
                       ParquetEnrichedRepository etfEnriched,
                       ParquetInstrumentsRepository etfInstruments) {
    }

    private Rig rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetKlineRepository etfKline =
                new ParquetKlineRepository(props.getDir(), "kline_etf_daily");
        ParquetEnrichedRepository etfEnriched =
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched");
        ParquetInstrumentsRepository etfInstruments =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf");
        DataStatusQryExe exe = new DataStatusQryExe(
                new ParquetEnrichedRepository(props.getDir()), etfEnriched, etfKline,
                etfInstruments);
        return new Rig(exe, etfKline, etfEnriched, etfInstruments);
    }

    private static void seedKline(ParquetKlineRepository repo, String symbol,
                                  LocalDate date, double close) {
        repo.upsert(List.of(new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7)));
    }

    private static void seedEnriched(ParquetEnrichedRepository repo, String symbol,
                                     LocalDate date, double close) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7);
        repo.upsert(List.of(EnrichedRow.builder(raw, raw).build()));
    }

    @Test
    void etfTablesServeRealStatsWhenSeeded() {
        Rig rig = rig();
        seedKline(rig.etfKline(), "510300.SH", D1, 4.0);
        seedKline(rig.etfKline(), "510300.SH", D2, 4.1);
        seedEnriched(rig.etfEnriched(), "510300.SH", D2, 4.1);
        rig.etfInstruments().upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "510300.SH", "沪深300ETF", "510300", "SH", "etf"),
                new ParquetInstrumentsRepository.InstrumentRow(
                        "510500.SH", null, "510500", "SH", "etf")));   // 无名档 → named=1

        var body = rig.exe().status();
        // etf_daily：上游归一化形状（*_date/symbols_covered，§四十一 勘误）
        @SuppressWarnings("unchecked")
        Map<String, Object> etfDaily = (Map<String, Object>) body.get("etf_daily");
        assertThat(etfDaily).isNotNull();
        assertThat(etfDaily.get("rows")).isEqualTo(2L);
        assertThat(etfDaily.get("earliest_date")).isEqualTo(D1.toString());
        assertThat(etfDaily.get("latest_date")).isEqualTo(D2.toString());
        assertThat(etfDaily.get("trading_days")).isEqualTo(2);
        assertThat(etfDaily.get("symbols_covered")).isEqualTo(1L);
        // etf_enriched：个股 enrichedTable 同形（earliest_date/latest_date 键）
        @SuppressWarnings("unchecked")
        Map<String, Object> etfEnriched = (Map<String, Object>) body.get("etf_enriched");
        assertThat(etfEnriched.get("rows")).isEqualTo(1L);
        assertThat(etfEnriched.get("latest_date")).isEqualTo(D2.toString());
        // etf_instruments：rows/symbols/named 三键（named 只计真名档）
        @SuppressWarnings("unchecked")
        Map<String, Object> etfInstruments = (Map<String, Object>) body.get("etf_instruments");
        assertThat(etfInstruments.get("rows")).isEqualTo(2L);
        assertThat(etfInstruments.get("named")).isEqualTo(1L);
    }

    @Test
    void etfTablesDegradeToNullWhenEmpty() {
        Rig rig = rig();
        var body = rig.exe().status();
        assertThat(body.get("etf_daily")).isNull();
        assertThat(body.get("etf_enriched")).isNull();
        assertThat(body.get("etf_instruments")).isNull();
        // 个股表位语义不受影响（冷启动 enriched 也 null）
        assertThat(body.get("enriched")).isNull();
    }
}
