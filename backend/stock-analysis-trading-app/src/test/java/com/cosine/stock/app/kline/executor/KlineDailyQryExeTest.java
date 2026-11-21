package com.cosine.stock.app.kline.executor;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicatorCalculator;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicatorCalculator;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M2-04：kline 查询指标列（KlineDailyQryExe）单元测试。
 * 路径矩阵（S1 域内层）：
 * 1) 回退计算：raw + adj_factor → 停牌过滤 → 前复权 → 双族指标（与计算器全量对拍）；
 * 2) 回看窗口：INDICATOR_LOOKBACK_DAYS 预热（ma60 非空的充分条件）；
 * 3) 优先 enriched：覆盖完整时读 enriched（已前复权）直接算指标，与回退路径逐位等价；
 * 4) 覆盖不全回退计算；5) 停牌行不出窗。
 */
class KlineDailyQryExeTest {

    static final String SYMBOL = "600519.SH";
    static final LocalDate START = LocalDate.of(2026, 1, 5);

    @TempDir
    Path dataDir;

    ParquetKlineRepository klineRepo;
    ParquetEnrichedRepository enrichedRepo;
    ParquetAdjFactorRepository adjRepo;
    ParquetKlineRepository etfKlineRepo;
    ParquetEnrichedRepository etfEnrichedRepo;
    ParquetAdjFactorRepository etfAdjRepo;
    ParquetInstrumentsRepository etfInstruments;
    ParquetInstrumentsRepository indexInstruments;
    KlineDailyQryExe exe;
    EnrichedUpdateExe enrichedUpdate;

    @BeforeEach
    void setUp() {
        klineRepo = new ParquetKlineRepository(dataDir.toString());
        enrichedRepo = new ParquetEnrichedRepository(dataDir.toString());
        adjRepo = new ParquetAdjFactorRepository(dataDir.toString());
        etfKlineRepo = new ParquetKlineRepository(dataDir.toString(), "kline_etf_daily");
        etfEnrichedRepo = new ParquetEnrichedRepository(dataDir.toString(), "kline_etf_enriched");
        etfAdjRepo = new ParquetAdjFactorRepository(dataDir.toString(), "adj_factor_etf");
        // 空目录 resolver：全部 symbol 判 stock——既有用例语义不变（etf 路由另测）
        etfInstruments = new ParquetInstrumentsRepository(dataDir.toString(), "instruments_etf");
        indexInstruments = new ParquetInstrumentsRepository(dataDir.toString(), "instruments_index");
        AssetTypeResolver resolver = new AssetTypeResolver(etfInstruments, indexInstruments);
        IndexDailyQryExe indexQry = new IndexDailyQryExe(
                new ParquetKlineRepository(dataDir.toString(), "kline_index_daily"),
                indexInstruments);
        exe = new KlineDailyQryExe(klineRepo, enrichedRepo, adjRepo,
                etfKlineRepo, etfEnrichedRepo, etfAdjRepo, resolver, indexQry,
                new ParquetInstrumentsRepository(dataDir.toString()));
        enrichedUpdate = new EnrichedUpdateExe(klineRepo, adjRepo, enrichedRepo,
                new ParquetInstrumentsRepository(dataDir.toString()));
    }

    static LocalDate day(int i) {
        return START.plusDays(i);
    }

    static KlineRow kline(int i) {
        double close = 10 + i;
        return new KlineRow(SYMBOL, day(i), close - 1, close + 1, close - 2, close,
                1000.0 + i, (1000.0 + i) * 10);
    }

    /** i in [0,n) 的原始行情序列（date 升序）。 */
    List<KlineRow> rawRows(int n) {
        List<KlineRow> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(kline(i));
        }
        klineRepo.upsert(rows);
        return rows;
    }

    /** 期望值口径：与实现同一组合（停牌过滤 → 前复权 → 单 symbol 全量计算）。 */
    static List<TrendBasicIndicators> expectedTrend(List<KlineRow> raw,
                                                    List<AdjustmentFactor> factors) {
        List<KlineRow> adjusted =
                ForwardAdjustmentCalculator.forwardAdjust(HaltDayFilter.filter(raw), factors);
        return TrendBasicIndicatorCalculator.compute(adjusted);
    }

    static List<OscillatorVolatilityIndicators> expectedOscillator(List<KlineRow> raw,
                                                                   List<AdjustmentFactor> factors) {
        List<KlineRow> adjusted =
                ForwardAdjustmentCalculator.forwardAdjust(HaltDayFilter.filter(raw), factors);
        return OscillatorVolatilityIndicatorCalculator.compute(adjusted);
    }

    @Test
    void fallbackComputesIndicatorsMatchingCalculators() {
        rawRows(130);

        KlineDailyQryExe.Result result = exe.query(SYMBOL, 10);

        assertThat(result.symbol()).isEqualTo(SYMBOL);
        assertThat(result.rows()).hasSize(10);
        assertThat(result.rows()).extracting(r -> r.kline().date())
                .containsExactlyElementsOf(IntStream.range(120, 130)
                        .mapToObj(KlineDailyQryExeTest::day).toList());

        List<TrendBasicIndicators> trend = expectedTrend(rawRows(130), List.of());
        List<OscillatorVolatilityIndicators> osc = expectedOscillator(rawRows(130), List.of());
        for (int i = 0; i < 10; i++) {
            KlineDailyQryExe.Row row = result.rows().get(i);
            assertThat(row.trend()).isEqualTo(trend.get(120 + i));
            assertThat(row.oscillator()).isEqualTo(osc.get(120 + i));
            // 无复权因子：OHLC 即原始价
            assertThat(row.kline().close()).isEqualTo(10 + 120 + i);
        }
        // 预热生效：窗口首行 ma60 已非 null（回看 120 分区 > 59 行预热）
        assertThat(result.rows().get(0).trend().ma60()).isNotNull();
        assertThat(result.rows().get(0).oscillator().rsi14()).isNotNull();
    }

    @Test
    void lookbackCappedAtAvailableHistory() {
        rawRows(30);

        KlineDailyQryExe.Result result = exe.query(SYMBOL, 5);

        assertThat(result.rows()).hasSize(5);
        // 历史不足 60：ma60 null（缺失列省略语义由 web 层处理）；ma5/MACD 正常
        assertThat(result.rows().get(4).trend().ma60()).isNull();
        assertThat(result.rows().get(4).trend().ma5()).isNotNull();
        assertThat(result.rows().get(4).oscillator().macdDif()).isNotNull();
    }

    @Test
    void enrichedPreferredPathEqualsComputedPath() {
        rawRows(10);
        enrichedUpdate.sync(List.of(SYMBOL));   // enriched 全覆盖窗口

        KlineDailyQryExe.Result result = exe.query(SYMBOL, 5);

        List<KlineRow> raw = rawRows(10);
        List<TrendBasicIndicators> trend = expectedTrend(raw, List.of());
        List<OscillatorVolatilityIndicators> osc = expectedOscillator(raw, List.of());
        for (int i = 0; i < 5; i++) {
            KlineDailyQryExe.Row row = result.rows().get(i);
            assertThat(row.trend()).isEqualTo(trend.get(5 + i));
            assertThat(row.oscillator()).isEqualTo(osc.get(5 + i));
            assertThat(row.kline().close()).isEqualTo(10 + 5 + i);
        }
    }

    @Test
    void enrichedOnlyDateIsServedFromEnrichedPartition() {
        rawRows(10);
        enrichedUpdate.sync(List.of(SYMBOL));
        // enriched 领先 raw 一个分区（day(10) 无 raw 行）：
        // 端点应从 enriched 分区出该行——enriched 优先路径的直接证据
        KlineRow ahead = new KlineRow(SYMBOL, day(10), 20.0, 21.0, 19.5, 20.5, 2000.0, 2.0e4);
        enrichedRepo.upsert(List.of(
                EnrichedRow.builder(ahead, ahead).streaks(new LimitStreak(0, 0)).build()));

        KlineDailyQryExe.Result result = exe.query(SYMBOL, 1);

        assertThat(result.rows()).hasSize(1);
        assertThat(result.rows().get(0).kline().date()).isEqualTo(day(10));
        assertThat(result.rows().get(0).kline().close()).isEqualTo(20.5);
        assertThat(result.rows().get(0).trend().changePct()).isNotNull();
    }

    @Test
    void partialEnrichedCoverageFallsBackToComputed() {
        List<KlineRow> raw = rawRows(10);
        // 仅 1 个分区有 enriched：覆盖不全 → 整窗回退计算（不混用两源）
        enrichedRepo.upsert(List.of(
                EnrichedRow.builder(raw.get(9), raw.get(9))
                        .streaks(new LimitStreak(0, 0)).build()));

        KlineDailyQryExe.Result result = exe.query(SYMBOL, 5);

        assertThat(result.rows()).hasSize(5);
        List<TrendBasicIndicators> trend = expectedTrend(raw, List.of());
        for (int i = 0; i < 5; i++) {
            assertThat(result.rows().get(i).trend()).isEqualTo(trend.get(5 + i));
        }
    }

    @Test
    void fallbackServesForwardAdjustedRowsWhenFactorsExist() {
        List<KlineRow> raw = rawRows(10);
        // 除权日 day(9) ex_factor=2 → 之前交易日复权价 = raw / 2
        List<AdjustmentFactor> factors = List.of(new AdjustmentFactor(SYMBOL, day(9), 2.0));
        adjRepo.upsert(factors);

        KlineDailyQryExe.Result result = exe.query(SYMBOL, 3);

        assertThat(result.rows()).hasSize(3);
        // day(7)/day(8) 前复权减半；day(9)（除权日当天）不复权
        assertThat(result.rows().get(0).kline().close()).isEqualTo(17.0 / 2);
        assertThat(result.rows().get(1).kline().close()).isEqualTo(18.0 / 2);
        assertThat(result.rows().get(2).kline().close()).isEqualTo(19.0);
        // 指标在前复权价上计算（与计算器便捷口径对拍）
        List<TrendBasicIndicators> trend = expectedTrend(raw, factors);
        for (int i = 0; i < 3; i++) {
            assertThat(result.rows().get(i).trend()).isEqualTo(trend.get(7 + i));
        }
    }

    @Test
    void haltRowsExcludedFromWindow() {
        List<KlineRow> rows = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            rows.add(i == 2
                    ? new KlineRow(SYMBOL, day(i), 0.0, 0.0, 0.0, 10 + i, 0.0, 0.0)
                    : kline(i));
        }
        klineRepo.upsert(rows);

        KlineDailyQryExe.Result result = exe.query(SYMBOL, day(0), day(4));

        // 停牌行不出窗（TSP enriched 无停牌行同语义）
        assertThat(result.rows()).extracting(r -> r.kline().date())
                .containsExactly(day(0), day(1), day(3), day(4));
        List<TrendBasicIndicators> trend = expectedTrend(rows, List.of());
        assertThat(result.rows().get(2).trend()).isEqualTo(trend.get(2));
    }

    @Test
    void emptyHistoryYieldsEmptyResult() {
        KlineDailyQryExe.Result result = exe.query(SYMBOL, 10);
        assertThat(result.rows()).isEmpty();
        assertThat(result.symbol()).isEqualTo(SYMBOL);
    }

    // ------------------------------------- 资产三路路由（checkpoint §三十六）

    static final String ETF_SYMBOL = "510300.SH";

    @Test
    void etfSymbolRoutesToEtfFacesWithAdjustment() {
        // 目录档 + etf 原始行情 + etf 因子 → 路由 kline_etf_daily/enriched 面，
        // 前复权生效（除权日前历史价改写），个股表行情不串面
        etfInstruments.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                ETF_SYMBOL, "沪深300ETF", "510300", "SH", "etf")));
        List<KlineRow> raw = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            raw.add(new KlineRow(ETF_SYMBOL, day(i), 4.0 + i, 4.2 + i, 3.9 + i,
                    4.1 + i, 1_000_000.0, 4.1e7));
        }
        etfKlineRepo.upsert(raw);
        etfAdjRepo.upsert(List.of(new AdjustmentFactor(ETF_SYMBOL, day(2), 0.5)));
        // 个股面故意同名无数据（不同 symbol 域）——路由错面即空

        KlineDailyQryExe.Result result = exe.query(ETF_SYMBOL, 3);
        assertThat(result.rows()).hasSize(3);
        assertThat(result.rows().get(0).kline().close()).isEqualTo(4.1 * 2);   // 前复权 ×2
        assertThat(result.rows().get(1).kline().close()).isEqualTo(5.1 * 2);
        assertThat(result.rows().get(2).kline().close()).isEqualTo(6.1);       // 除权日当日不动
        assertThat(result.rows().get(0).trend()).isNotNull();                  // 指标照常现算
        // M53：ETF 面不出未复权/判定价块（无涨跌幅口径，不伪造）——键缺席即 vendor 回退
        assertThat(result.rows().get(0).raw()).isNull();
        assertThat(result.rows().get(0).limits()).isNull();
    }

    @Test
    void indexSymbolDelegatesToIndexFace() {
        indexInstruments.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "000300.SH", "沪深300", "000300", "SH", "index")));
        ParquetKlineRepository indexKline =
                new ParquetKlineRepository(dataDir.toString(), "kline_index_daily");
        List<KlineRow> raw = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            raw.add(new KlineRow("000300.SH", day(i), 4000 + i, 4020 + i,
                    3990 + i, 4010 + i, 100_000_000.0, 4.0e11));
        }
        indexKline.upsert(raw);

        KlineDailyQryExe.Result result = exe.query("000300.SH", 4);
        assertThat(result.rows()).hasSize(4);
        assertThat(result.rows().get(3).kline().close()).isEqualTo(4013.0);
        assertThat(result.rows().get(0).trend()).isNotNull();   // IndexDailyQryExe 现算复用
        // index 面同样不出 raw/limits 块
        assertThat(result.rows().get(0).raw()).isNull();
        assertThat(result.rows().get(0).limits()).isNull();
    }
}
