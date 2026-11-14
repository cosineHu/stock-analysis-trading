package com.cosine.stock.app.data.executor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.financial.FinancialTableStore;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Data 页状态面板（checkpoint §四十 etf 三表位 + §四十二 剩余槽位真值）：
 * etf_daily/etf_enriched/etf_instruments + daily（hasData 解锁键）/index_daily/
 * index_instruments/adj_factor/minute/financials；无数据 → null 优雅降级；
 * instruments（个股目录面本仓无写入方）恒 null。
 */
class DataStatusQryExeEtfTablesTest {

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate D1 = LocalDate.of(2026, 7, 6);
    static final LocalDate D2 = LocalDate.of(2026, 7, 7);

    private record Rig(DataStatusQryExe exe, ParquetKlineRepository etfKline,
                       ParquetEnrichedRepository etfEnriched,
                       ParquetInstrumentsRepository etfInstruments,
                       ParquetKlineRepository kline, ParquetKlineRepository indexKline,
                       ParquetInstrumentsRepository indexInstruments,
                       ParquetAdjFactorRepository adjFactor,
                       ParquetMinuteKlineRepository minute) {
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
        ParquetKlineRepository kline = new ParquetKlineRepository(props.getDir());
        ParquetKlineRepository indexKline =
                new ParquetKlineRepository(props.getDir(), "kline_index_daily");
        ParquetInstrumentsRepository indexInstruments =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_index");
        ParquetAdjFactorRepository adjFactor = new ParquetAdjFactorRepository(props.getDir());
        ParquetMinuteKlineRepository minute = new ParquetMinuteKlineRepository(props.getDir());
        DataStatusQryExe exe = new DataStatusQryExe(
                new ParquetEnrichedRepository(props.getDir()), etfEnriched, etfKline,
                etfInstruments, kline, indexKline, indexInstruments, adjFactor, minute,
                new FinancialTableStore(props));
        return new Rig(exe, etfKline, etfEnriched, etfInstruments, kline, indexKline,
                indexInstruments, adjFactor, minute);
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

    @Test
    void dailySlotUnlocksHasDataGateWithRealStats() {
        Rig rig = rig();
        seedKline(rig.kline(), "600519.SH", D1, 1700.0);
        seedKline(rig.kline(), "600519.SH", D2, 1710.0);
        seedKline(rig.kline(), "000001.SZ", D2, 11.0);

        var body = rig.exe().status();
        @SuppressWarnings("unchecked")
        Map<String, Object> daily = (Map<String, Object>) body.get("daily");
        assertThat(daily).isNotNull();
        assertThat(daily.get("rows")).isEqualTo(3L);
        assertThat(daily.get("earliest_date")).isEqualTo(D1.toString());
        assertThat(daily.get("latest_date")).isEqualTo(D2.toString());
        assertThat(daily.get("trading_days")).isEqualTo(2);
        assertThat(daily.get("symbols_covered")).isEqualTo(2L);   // 最新分区两标的
        // storage 块 daily 真实聚合（§四十二；微型测试文件 MB 两位舍入可为 0，
        // 断言文件数与键存在）
        @SuppressWarnings("unchecked")
        Map<String, Object> storage = (Map<String, Object>) body.get("storage");
        assertThat(storage.get("daily_files")).isEqualTo(2);
        assertThat(storage).containsKeys("daily_size_mb", "minute_size_mb",
                "adj_factor_size_mb", "total_size_mb");
    }

    @Test
    void indexAndAdjFactorAndMinuteSlotsServeRealStats() {
        Rig rig = rig();
        // 指数日K + 目录
        seedKline(rig.indexKline(), "000300.SH", D1, 3900.0);
        seedKline(rig.indexKline(), "000300.SH", D2, 3910.0);
        rig.indexInstruments().upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "000300.SH", "沪深300", "000300", "SH", "index"),
                new ParquetInstrumentsRepository.InstrumentRow(
                        "000905.SH", null, "000905", "SH", "index")));
        // 个股日K（adj_factor 日期边界对齐它）
        seedKline(rig.kline(), "600519.SH", D1, 1700.0);
        seedKline(rig.kline(), "600519.SH", D2, 1710.0);
        // 复权因子：区内一条 + 区外一条（区外不计 trading_days/symbols）
        rig.adjFactor().upsert(List.of(
                new AdjustmentFactor("600519.SH", D1, 1.0),
                new AdjustmentFactor("999999.SH", LocalDate.of(2020, 1, 1), 2.0)));
        // 分钟K（两分区）
        rig.minute().upsert(List.of(new MinuteKlineRow("600519.SH",
                D1.atTime(9, 31), 1700.0, 1702.0, 1699.0, 1701.0, 100.0, 170_100.0)));

        var body = rig.exe().status();
        @SuppressWarnings("unchecked")
        Map<String, Object> indexDaily = (Map<String, Object>) body.get("index_daily");
        assertThat(indexDaily).isNotNull();
        assertThat(indexDaily.get("rows")).isEqualTo(2L);
        assertThat(indexDaily.get("latest_date")).isEqualTo(D2.toString());
        @SuppressWarnings("unchecked")
        Map<String, Object> indexInstruments = (Map<String, Object>) body.get("index_instruments");
        assertThat(indexInstruments.get("rows")).isEqualTo(2L);
        assertThat(indexInstruments.get("symbols_covered")).isEqualTo(2L);
        assertThat(indexInstruments.get("named")).isEqualTo(1L);
        assertThat(indexInstruments.get("latest_as_of")).isNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> adjFactor = (Map<String, Object>) body.get("adj_factor");
        // rows = 全量（含区外），symbols/trading_days 只计区内（上游语义）
        assertThat(adjFactor.get("rows")).isEqualTo(2L);
        assertThat(adjFactor.get("symbols_covered")).isEqualTo(1L);
        assertThat(adjFactor.get("trading_days")).isEqualTo(1);
        // 边界 = kline_daily 覆盖区间（非因子事件日）
        assertThat(adjFactor.get("earliest_date")).isEqualTo(D1.toString());
        assertThat(adjFactor.get("latest_date")).isEqualTo(D2.toString());
        @SuppressWarnings("unchecked")
        Map<String, Object> minute = (Map<String, Object>) body.get("minute");
        // 轻量口径：rows/symbols 恒 0，只报日期边界（上游 _safe_aggregate_minute 同形）
        assertThat(minute.get("rows")).isEqualTo(0L);
        assertThat(minute.get("trading_days")).isEqualTo(1);
        assertThat(minute.get("latest_date")).isEqualTo(D1.toString());
    }

    @Test
    void adjFactorDegradesToNullWithoutDailyFace() {
        Rig rig = rig();
        rig.adjFactor().upsert(List.of(
                new AdjustmentFactor("600519.SH", D1, 1.0)));
        var body = rig.exe().status();
        // 无日K面 → 无覆盖区间 → null（上游语义：日期范围取自 kline_daily）
        assertThat(body.get("adj_factor")).isNull();
    }

    @Test
    void financialsSlotServesTableBreakdown() {
        Rig rig = rig();
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        FinancialTableStore store = new FinancialTableStore(props);
        store.writeTable("income", List.of(
                Map.of("symbol", "600519.SH", "revenue", 1.0),
                Map.of("symbol", "000001.SZ", "revenue", 2.0)));
        store.writeTable("metrics", List.of(Map.of("symbol", "600519.SH", "eps", 1.0)));

        var body = rig.exe().status();
        @SuppressWarnings("unchecked")
        Map<String, Object> financials = (Map<String, Object>) body.get("financials");
        assertThat(financials).isNotNull();
        assertThat(financials.get("rows")).isEqualTo(3L);
        @SuppressWarnings("unchecked")
        Map<String, Object> tables = (Map<String, Object>) financials.get("tables");
        @SuppressWarnings("unchecked")
        Map<String, Object> income = (Map<String, Object>) tables.get("income");
        assertThat(income.get("rows")).isEqualTo(2L);
        assertThat(income.get("symbols")).isEqualTo(2L);
        @SuppressWarnings("unchecked")
        Map<String, Object> shares = (Map<String, Object>) tables.get("shares");
        assertThat(shares.get("rows")).isEqualTo(0L);   // 空表如实 0（全空才整体 null）
    }

    @Test
    void instrumentsSlotStaysNullHonestNoFace() {
        Rig rig = rig();
        var body = rig.exe().status();
        // 个股目录面本仓无写入方（标的目录从 kline 分区推导）——诚实 null
        assertThat(body.get("instruments")).isNull();
        assertThat(body.get("index_enriched")).isNull();   // 指数无 enriched 分表同理
    }
}
