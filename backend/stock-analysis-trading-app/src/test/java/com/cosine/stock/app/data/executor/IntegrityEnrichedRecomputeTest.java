package com.cosine.stock.app.data.executor;

import com.cosine.stock.app.kline.executor.EnrichedUpdateExe;
import com.cosine.stock.app.kline.executor.EtfEnrichedUpdateExe;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 修补后的 enriched 依赖重算（M149）：只补原始日K分区时，分析面（选股/回测/自选/
 * 监控）仍读修补前的 enriched 陈旧行——本锁证明「修补 → enriched 落盘」这一环真的
 * 接上了，且 index 无生产面时如实跳过、失败按族收集不连坐。
 */
class IntegrityEnrichedRecomputeTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 25);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 26);

    @TempDir
    Path tempDir;

    private record Wiring(IntegrityEnrichedRecompute recompute,
                          ParquetEnrichedRepository stockEnriched,
                          ParquetEnrichedRepository etfEnriched) {
    }

    private Wiring wiring() {
        String root = tempDir.toString();
        ParquetKlineRepository stockKline = new ParquetKlineRepository(root);
        ParquetKlineRepository etfKline = new ParquetKlineRepository(root, "kline_etf_daily");
        ParquetEnrichedRepository stockEnriched = new ParquetEnrichedRepository(root);
        ParquetEnrichedRepository etfEnriched =
                new ParquetEnrichedRepository(root, "kline_etf_enriched");
        ParquetInstrumentsRepository instruments = new ParquetInstrumentsRepository(root);
        EnrichedUpdateExe stock = new EnrichedUpdateExe(stockKline,
                new ParquetAdjFactorRepository(root), stockEnriched, instruments);
        EtfEnrichedUpdateExe etf = new EtfEnrichedUpdateExe(etfKline,
                new ParquetAdjFactorRepository(root, "adj_factor_etf"), etfEnriched);
        return new Wiring(new IntegrityEnrichedRecompute(stock, etf), stockEnriched, etfEnriched);
    }

    private static void seed(ParquetKlineRepository repo, String symbol, LocalDate date,
                             double close) {
        repo.upsert(List.of(new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7)));
    }

    @Test
    void stockRepairTriggersEnrichedRewrite() {
        Wiring w = wiring();
        String root = tempDir.toString();
        seed(new ParquetKlineRepository(root), "600519.SH", D1, 1500);
        seed(new ParquetKlineRepository(root), "600519.SH", D2, 1520);

        Map<String, Object> result = w.recompute().run(Map.of("stock", List.of("600519.SH")));

        @SuppressWarnings("unchecked")
        Map<String, Object> stock = (Map<String, Object>) result.get("stock");
        assertThat(stock).isNotNull();
        assertThat(stock.get("symbols")).isEqualTo(1);
        assertThat((Integer) stock.get("rows")).isEqualTo(2);
        // 依赖面真的落盘了（不是只回了个数）
        assertThat(w.stockEnriched().readDaily("600519.SH", 10)).hasSize(2);
        assertThat(result).doesNotContainKey("errors");
    }

    @Test
    void etfRepairRoutesToEtfEnrichedTable() {
        Wiring w = wiring();
        seed(new ParquetKlineRepository(tempDir.toString(), "kline_etf_daily"),
                "510300.SH", D1, 4.0);

        Map<String, Object> result = w.recompute().run(Map.of("etf", List.of("510300.SH")));

        @SuppressWarnings("unchecked")
        Map<String, Object> etf = (Map<String, Object>) result.get("etf");
        assertThat(etf).isNotNull();
        assertThat((Integer) etf.get("rows")).isEqualTo(1);
        assertThat(w.etfEnriched().readDaily("510300.SH", 10)).hasSize(1);
        // 两族分表：ETF 不污染 stock enriched
        assertThat(w.stockEnriched().readDaily("510300.SH", 10)).isEmpty();
    }

    @Test
    void indexAssetIsSkippedHonestly() {
        Wiring w = wiring();
        Map<String, Object> result = w.recompute().run(Map.of("index", List.of("000001.SH")));

        assertThat(result.get("skipped_assets")).isEqualTo(List.of("index"));
        assertThat(result).doesNotContainKey("index");
    }

    @Test
    void failureIsCollectedPerAssetWithoutCrossContamination() {
        Wiring w = wiring();
        seed(new ParquetKlineRepository(tempDir.toString()), "600519.SH", D1, 1500);

        // 非法代码让 Thscode.normalize 抛错：失败按族收集，另一族照常完成
        Map<String, Object> result = w.recompute().run(Map.of(
                "stock", List.of("not-a-code"),
                "etf", List.of("510300.SH")));

        @SuppressWarnings("unchecked")
        List<String> errors = (List<String>) result.get("errors");
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).startsWith("stock：enriched 重算失败");
        @SuppressWarnings("unchecked")
        Map<String, Object> etf = (Map<String, Object>) result.get("etf");
        assertThat(etf).isNotNull();   // 无 etf 行情 → 0 行但不算失败
        assertThat((Integer) etf.get("rows")).isZero();
    }

    @Test
    void emptyTouchedIsNoOp() {
        assertThat(wiring().recompute().run(Map.of())).isEmpty();
        assertThat(wiring().recompute().run(null)).isEmpty();
    }
}
