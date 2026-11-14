package com.cosine.stock.app.factor;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 因子面板资产面路由（checkpoint §三十九）：asset_type=etf → kline_etf_enriched
 * 分表——此前 etf 请求静默用个股面板（校验在而路由缺的静默错数据）。面隔离互证；
 * 交易日轴/最新交易日按面取值；stock 缺省现行为不变。
 */
class FactorPanelLoaderFaceRoutingTest {

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate D1 = LocalDate.of(2026, 7, 6);
    static final LocalDate D2 = LocalDate.of(2026, 7, 7);
    static final LocalDate D3 = LocalDate.of(2026, 7, 8);

    private static void seed(ParquetEnrichedRepository repo, String symbol,
                             LocalDate date, double close) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7);
        repo.upsert(List.of(EnrichedRow.builder(raw, raw).build()));
    }

    private record Rig(FactorPanelLoader loader, ParquetEnrichedRepository stockRepo,
                       ParquetEnrichedRepository etfRepo) {
    }

    private Rig rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetEnrichedRepository stockRepo = new ParquetEnrichedRepository(props.getDir());
        ParquetEnrichedRepository etfRepo =
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched");
        return new Rig(new FactorPanelLoader(stockRepo, etfRepo), stockRepo, etfRepo);
    }

    @Test
    void etfFaceLoadsFromEtfTableNotStockPanel() {
        Rig rig = rig();
        seed(rig.etfRepo(), "510300.SH", D1, 4.0);
        seed(rig.etfRepo(), "510300.SH", D2, 4.05);
        seed(rig.stockRepo(), "600001.SH", D1, 10.0);

        FactorMatrix etfMatrix = rig.loader().loadFullHistory(Set.of("510300.SH"), D2, "etf");
        assertThat(etfMatrix.rowCount()).isEqualTo(2);   // 1 标的 × 2 日

        // 面隔离反证：etf symbol 落个股面 = 空（静默错数据的直接回归锚——
        // 修复前此处会错误返回个股面行）
        FactorMatrix stockMatrix = rig.loader().loadFullHistory(Set.of("510300.SH"), D2);
        assertThat(stockMatrix.rowCount()).isZero();
    }

    @Test
    void tradingDatesAndLatestRouteByFace() {
        Rig rig = rig();
        seed(rig.stockRepo(), "600001.SH", D3, 10.2);
        seed(rig.etfRepo(), "510300.SH", D2, 4.05);

        assertThat(rig.loader().latestDate()).isEqualTo(D3);
        assertThat(rig.loader().latestDate("etf")).isEqualTo(D2);
        assertThat(rig.loader().tradingDatesUpTo(D3, "etf")).containsExactly(D2);
        assertThat(rig.loader().tradingDatesUpTo(D3)).containsExactly(D3);
    }
}
