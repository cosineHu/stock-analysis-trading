package com.cosine.stock.app.screener;

import java.time.LocalDate;
import java.util.List;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 求值资产面路由（checkpoint §三十五）：stock → kline_daily_enriched，
 * etf → kline_etf_enriched（两分表互不可见）；normalizeAssetType 归一 +
 * 未知面 fail-closed SCREENER-007；etf 面冷启动（无分区）→ 空 as_of 不造数。
 */
class ScreenerAssetFaceRoutingTest {

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate D1 = LocalDate.of(2026, 7, 8);
    static final LocalDate D2 = LocalDate.of(2026, 7, 9);

    private record Rig(ScreenerStage1Exe stage1, ScreenerMarketView marketView,
                       ParquetEnrichedRepository stockEnriched,
                       ParquetEnrichedRepository etfEnriched) {
    }

    private Rig rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetEnrichedRepository stockEnriched = new ParquetEnrichedRepository(props.getDir());
        ParquetEnrichedRepository etfEnriched =
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched");
        // M131：Stage1 增名称面依赖（ST 排除）；本测试不涉及名称 → 空 instruments
        return new Rig(new ScreenerStage1Exe(stockEnriched, etfEnriched,
                new com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository(
                        props.getDir())),
                new ScreenerMarketView(stockEnriched, etfEnriched),
                stockEnriched, etfEnriched);
    }

    private static void seed(ParquetEnrichedRepository repo, String symbol, LocalDate date,
                             double close) {
        seed(repo, symbol, date, close, close * 1.0e7);
    }

    private static void seed(ParquetEnrichedRepository repo, String symbol, LocalDate date,
                             double close, double amount) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, amount);
        repo.upsert(List.of(EnrichedRow.builder(raw, raw).build()));
    }

    @Test
    void facesRouteToTheirOwnEnrichedTables() {
        Rig rig = rig();
        seed(rig.stockEnriched(), "600001.SH", D2, 10.0);
        seed(rig.etfEnriched(), "510300.SH", D2, 4.0);

        var stock = rig.stage1().select(D2, null);
        assertThat(stock.candidates()).extracting(ScreenerStage1Exe.Candidate::symbol)
                .containsExactly("600001.SH");

        var etf = rig.stage1().select(D2, null, ScreenerStage1Exe.ASSET_ETF);
        assertThat(etf.candidates()).extracting(ScreenerStage1Exe.Candidate::symbol)
                .containsExactly("510300.SH");
    }

    @Test
    void lowPriceEtfPassesBasicFilterWhileStockDoesNot() {
        // TSP #215 / 878c3e511：ETF 单价普遍 0.5~7 元，price_min=3 的股票专属
        // 价格带会把 ETF 候选在运行期静默清零；非股票面须中和价格界，保留成交额。
        Rig rig = rig();
        // 低价 ETF 单价 < 3 但成交额过 0.2 亿门槛 → 应保留（价格带被中和）
        seed(rig.etfEnriched(), "510300.SH", D2, 1.2, 1.0e8);
        seed(rig.stockEnriched(), "600001.SH", D2, 1.2, 1.0e8); // 同价个股被股票带过滤

        var etf = rig.stage1().select(D2, null, ScreenerStage1Exe.ASSET_ETF);
        assertThat(etf.candidates()).extracting(ScreenerStage1Exe.Candidate::symbol)
                .containsExactly("510300.SH");

        var stock = rig.stage1().select(D2, null, ScreenerStage1Exe.ASSET_STOCK);
        assertThat(stock.candidates()).isEmpty();
    }

    @Test
    void etfWindowsComeFromEtfTableOnly() {
        Rig rig = rig();
        seed(rig.stockEnriched(), "600001.SH", D1, 10.0);
        seed(rig.stockEnriched(), "600001.SH", D2, 10.1);
        seed(rig.etfEnriched(), "510300.SH", D1, 4.0);
        seed(rig.etfEnriched(), "510300.SH", D2, 4.05);

        var windows = rig.marketView().loadWindows(List.of("510300.SH", "600001.SH"),
                D2, ScreenerStage1Exe.ASSET_ETF);
        assertThat(windows).containsOnlyKeys("510300.SH");
        assertThat(windows.get("510300.SH")).hasSize(2);
        assertThat(windows.get("510300.SH").get(1).close()).isEqualTo(4.05);
    }

    @Test
    void etfColdStartYieldsEmptyWithoutFabrication() {
        Rig rig = rig();
        var etf = rig.stage1().select(null, null, ScreenerStage1Exe.ASSET_ETF);
        assertThat(etf.asOf()).isNull();
        assertThat(etf.candidates()).isEmpty();
        assertThat(rig.stage1().resolveAsOf(null, ScreenerStage1Exe.ASSET_ETF)).isNull();
    }

    @Test
    void normalizeAssetTypeFailsClosedOnUnknown() {
        assertThat(ScreenerStage1Exe.normalizeAssetType(null))
                .isEqualTo(ScreenerStage1Exe.ASSET_STOCK);
        assertThat(ScreenerStage1Exe.normalizeAssetType(""))
                .isEqualTo(ScreenerStage1Exe.ASSET_STOCK);
        assertThat(ScreenerStage1Exe.normalizeAssetType("stock"))
                .isEqualTo(ScreenerStage1Exe.ASSET_STOCK);
        assertThat(ScreenerStage1Exe.normalizeAssetType("etf"))
                .isEqualTo(ScreenerStage1Exe.ASSET_ETF);
        assertThatThrownBy(() -> ScreenerStage1Exe.normalizeAssetType("index"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("asset_type must be 'stock' or 'etf'")
                .satisfies(e -> assertThat(((BizException) e).getErrCode())
                        .isEqualTo("SCREENER-007"));
    }
}
