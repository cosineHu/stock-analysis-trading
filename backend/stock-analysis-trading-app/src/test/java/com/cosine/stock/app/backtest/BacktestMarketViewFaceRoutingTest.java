package com.cosine.stock.app.backtest;

import java.time.LocalDate;
import java.util.List;

import com.cosine.stock.domain.backtest.StrategyBacktestService;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回测面板资产面路由（checkpoint §三十八）：asset_type=etf → kline_etf_enriched
 * 分表（面隔离互证）；缓存键含面（同参数双面不串缓存）；latestDate 按面取值；
 * stock 缺省现行为不变。
 */
class BacktestMarketViewFaceRoutingTest {

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate D1 = LocalDate.of(2026, 7, 6);
    static final LocalDate D2 = LocalDate.of(2026, 7, 7);
    static final LocalDate D3 = LocalDate.of(2026, 7, 8);

    private BacktestMarketView view(ParquetEnrichedRepository stock,
                                    ParquetEnrichedRepository etf) {
        return new BacktestMarketView(stock, etf, factors(),
                new com.cosine.stock.domain.backtest.PanelCache<>(4, 180_000L));
    }

    /** M150：hfq 因子面（本测试只跑 qfq，因子表空目录即恒等）。 */
    private BackwardAdjustmentFactors factors() {
        String root = dir.toAbsolutePath().toString();
        return new BackwardAdjustmentFactors(
                new com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository(root),
                new com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository(
                        root, "adj_factor_etf"));
    }

    private static void seed(ParquetEnrichedRepository repo, String symbol,
                             LocalDate date, double close) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7);
        repo.upsert(List.of(EnrichedRow.builder(raw, raw).build()));
    }

    @Test
    void etfFaceLoadsFromEtfTableAndStockStaysIsolated() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetEnrichedRepository stockRepo = new ParquetEnrichedRepository(props.getDir());
        ParquetEnrichedRepository etfRepo =
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched");
        seed(stockRepo, "600001.SH", D1, 10.0);
        seed(stockRepo, "600001.SH", D2, 10.1);
        seed(etfRepo, "510300.SH", D1, 4.0);
        seed(etfRepo, "510300.SH", D2, 4.05);
        BacktestMarketView view = view(stockRepo, etfRepo);

        StrategyBacktestService.PanelData etfPanel =
                view.load(List.of("510300.SH"), D1, D2, "etf");
        assertThat(etfPanel.barsBySymbol()).containsOnlyKeys("510300.SH");
        assertThat(etfPanel.barsBySymbol().get("510300.SH")).hasSize(2);
        assertThat(etfPanel.barsBySymbol().get("510300.SH").get(1).close()).isEqualTo(4.05);

        // 面隔离反证：etf symbol 落 stock 面 = 空（同面板缓存不串）
        StrategyBacktestService.PanelData stockPanel =
                view.load(List.of("510300.SH"), D1, D2, "stock");
        assertThat(stockPanel.barsBySymbol()).isEmpty();
    }

    @Test
    void latestDateRoutesByFace() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetEnrichedRepository stockRepo = new ParquetEnrichedRepository(props.getDir());
        ParquetEnrichedRepository etfRepo =
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched");
        seed(stockRepo, "600001.SH", D3, 10.2);
        seed(etfRepo, "510300.SH", D2, 4.05);
        BacktestMarketView view = view(stockRepo, etfRepo);

        assertThat(view.latestDate()).isEqualTo(D3);              // stock 缺省
        assertThat(view.latestDate("etf")).isEqualTo(D2);         // etf 面独立日历
        assertThat(view.latestDate("index")).isEqualTo(D3);       // 未知面退 stock（校验前置拦截）
    }

    @Test
    void emptyEtfFaceYieldsEmptyPanelWithoutFabrication() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        BacktestMarketView view = view(
                new ParquetEnrichedRepository(props.getDir()),
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched"));
        StrategyBacktestService.PanelData panel =
                view.load(List.of("510300.SH"), D1, D2, "etf");
        assertThat(panel.barsBySymbol()).isEmpty();
        assertThat(view.latestDate("etf")).isNull();   // 冷启动：无任何分区
    }
}
