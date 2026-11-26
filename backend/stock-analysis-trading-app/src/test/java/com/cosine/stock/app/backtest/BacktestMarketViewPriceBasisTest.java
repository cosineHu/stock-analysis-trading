package com.cosine.stock.app.backtest;

import com.cosine.stock.domain.backtest.PriceBasis;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 回测面板价格口径（M150）：pfq 面板逐位不变；hfq 面板 = qfq × total，并附逐日
 * cum_t（整手/成交价回交易所口径的输入面）。
 */
class BacktestMarketViewPriceBasisTest {

    private static final String SYMBOL = "600519.SH";
    private static final LocalDate D1 = LocalDate.of(2026, 7, 6);
    private static final LocalDate D2 = LocalDate.of(2026, 7, 7);
    private static final LocalDate D3 = LocalDate.of(2026, 7, 8);
    /** 除权日（留在一侧窗口内，便于看 total 与 cum 的分离）。 */
    private static final LocalDate EX_DATE = LocalDate.of(2026, 7, 2);

    @TempDir
    Path dir;

    private BacktestMarketView view() {
        String root = dir.toAbsolutePath().toString();
        ParquetEnrichedRepository enriched = new ParquetEnrichedRepository(root);
        ParquetEnrichedRepository etf = new ParquetEnrichedRepository(root, "kline_etf_enriched");
        return new BacktestMarketView(enriched, etf,
                new BackwardAdjustmentFactors(
                        new ParquetAdjFactorRepository(root),
                        new ParquetAdjFactorRepository(root, "adj_factor_etf")),
                new com.cosine.stock.domain.backtest.PanelCache<>(4, 180_000L));
    }

    private void seed(ParquetEnrichedRepository repo, LocalDate date, double close) {
        KlineRow raw = new KlineRow(SYMBOL, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7);
        repo.upsert(List.of(com.cosine.stock.domain.indicator.EnrichedRow.builder(raw, raw).build()));
    }

    private void seedFactor(double exFactor) {
        new ParquetAdjFactorRepository(dir.toAbsolutePath().toString()).upsert(
                List.of(new AdjustmentFactor(SYMBOL, EX_DATE, exFactor)));
    }

    @Test
    void qfqPanelIsUntouched() {
        ParquetEnrichedRepository enriched =
                new ParquetEnrichedRepository(dir.toAbsolutePath().toString());
        seed(enriched, D1, 100.0);
        seed(enriched, D2, 110.0);
        seed(enriched, D3, 121.0);
        seedFactor(2.0);

        var panel = view().load(List.of(SYMBOL), D1, D3, "stock", PriceBasis.QFQ);

        assertThat(panel.priceBasis()).isEqualTo(PriceBasis.QFQ);
        assertThat(panel.scales()).isEmpty();
        var bars = panel.barsBySymbol().get(SYMBOL);
        assertThat(bars).isNotEmpty();
        assertThat(bars.get(bars.size() - 1).close()).isEqualTo(121.0);
    }

    @Test
    void hfqPanelScalesByTotalAndCarriesCumScale() {
        ParquetEnrichedRepository enriched =
                new ParquetEnrichedRepository(dir.toAbsolutePath().toString());
        seed(enriched, D1, 100.0);
        seed(enriched, D2, 110.0);
        seed(enriched, D3, 121.0);
        seedFactor(2.0);

        var panel = view().load(List.of(SYMBOL), D1, D3, "stock", PriceBasis.HFQ);

        assertThat(panel.priceBasis()).isEqualTo(PriceBasis.HFQ);
        var bars = panel.barsBySymbol().get(SYMBOL);
        assertThat(bars).isNotEmpty();
        // total = 2.0（唯一事件），故后复权价 = qfq × 2
        assertThat(bars.get(bars.size() - 1).close()).isCloseTo(242.0, within(1e-9));
        // 窗口全在除权日之后 → cum = total = 2.0（除权日之前的 cum 见
        // BackwardAdjustmentFactorsTest：同一 cum 公式，此处只锁面板接线）
        var scales = panel.scales().get(SYMBOL);
        assertThat(scales).isNotNull();
        assertThat(scales.get(D1)).isCloseTo(2.0, within(1e-12));
        // 交易所口径回归：后复权价 ÷ cum = 原始（qfq）价
        assertThat(bars.get(bars.size() - 1).close() / scales.get(D3))
                .isCloseTo(121.0, within(1e-9));
    }

    @Test
    void hfqWithoutEventsIsIdentity() {
        ParquetEnrichedRepository enriched =
                new ParquetEnrichedRepository(dir.toAbsolutePath().toString());
        seed(enriched, D1, 100.0);
        seed(enriched, D2, 110.0);

        var panel = view().load(List.of(SYMBOL), D1, D2, "stock", PriceBasis.HFQ);

        var bars = panel.barsBySymbol().get(SYMBOL);
        assertThat(bars.get(bars.size() - 1).close()).isEqualTo(110.0);
        assertThat(panel.scales().get(SYMBOL).get(D2)).isEqualTo(1.0);
    }
}
