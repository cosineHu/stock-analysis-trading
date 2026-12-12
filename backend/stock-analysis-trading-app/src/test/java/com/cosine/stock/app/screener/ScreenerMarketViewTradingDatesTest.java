package com.cosine.stock.app.screener;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M154 策略可选交易日（上游 /api/screener/trading-dates 的
 * {@link ScreenerMarketView#tradingDates} 侧）：分区日期升序、≤ 今天（未来分区
 * 不入——上游 end=today 同语义）、asset_type 面隔离（etf → kline_etf_enriched）；
 * 工作日过滤在控制器装配层（FlowTest 覆盖），本类只锁视图枚举语义。
 */
class ScreenerMarketViewTradingDatesTest {

    /** 上游 tivelo_market_cn 沪市日历同源（视图硬编码 Asia/Shanghai「今天」）。 */
    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate D1 = LocalDate.of(2026, 6, 1);
    static final LocalDate D2 = LocalDate.of(2026, 6, 2);

    private static void seed(ParquetEnrichedRepository repo, String symbol,
                             LocalDate date, double close) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7);
        repo.upsert(List.of(EnrichedRow.builder(raw, raw).build()));
    }

    private ScreenerMarketView view(ParquetEnrichedRepository stock,
                                    ParquetEnrichedRepository etf) {
        return new ScreenerMarketView(stock, etf);
    }

    @Test
    void ascendingUpToTodayAndFaceIsolated() {
        LocalDate future = LocalDate.now(SHANGHAI).plusDays(10);
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetEnrichedRepository stockRepo = new ParquetEnrichedRepository(props.getDir());
        ParquetEnrichedRepository etfRepo =
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched");
        seed(stockRepo, "600001.SH", D2, 10.1);      // 乱序落盘 → 枚举仍须升序
        seed(stockRepo, "600001.SH", D1, 10.0);
        seed(stockRepo, "600001.SH", future, 11.0);  // 未来分区（不该发生，防御不入）
        seed(etfRepo, "510300.SH", D1, 4.0);
        ScreenerMarketView marketView = view(stockRepo, etfRepo);

        List<LocalDate> stockDates = marketView.tradingDates("stock");
        assertThat(stockDates).containsExactly(D1, D2);   // 升序 + 未来分区排除
        assertThat(marketView.tradingDates("etf")).containsExactly(D1);  // 面隔离
        assertThat(marketView.tradingDates("index")).containsExactly(D1, D2); // 未知面退 stock
    }

    @Test
    void coldFaceYieldsEmptyList() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ScreenerMarketView marketView = view(
                new ParquetEnrichedRepository(props.getDir()),
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched"));
        assertThat(marketView.tradingDates("stock")).isEmpty();
        assertThat(marketView.tradingDates("etf")).isEmpty();
    }
}
