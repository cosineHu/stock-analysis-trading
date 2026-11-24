package com.cosine.stock.app.screener;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M131：初筛 ST 排除（TSP {@code DEFAULT_BASIC_FILTER.exclude_st}）。
 *
 * <p>缺陷背景：{@code isStRisk} 早在 M2 就写好了，注释说「名称表接入后自动生效」，
 * 但 {@code select()} 从未取名称面 → 该方法**从未被调用**。instruments 名称表
 * 早已在位（OverviewQryExe / StockDetailQryExe 都在用），于是 2026-11-20 实测
 * 4842 只候选里有 **67 只 ST/\*ST** 混进了选股池（1.4%）。
 *
 * <p>本测试锁定三条：
 * <ol>
 *   <li>名称含 ST → 排除；</li>
 *   <li>名称缺失（instruments 无该 symbol）→ **不排除**（缺料不臆造，宁宽勿严）；</li>
 *   <li>ETF 面（无名称表）→ 不排除（ETF 无 ST 概念）。</li>
 * </ol>
 */
class ScreenerStage1StExclusionTest {

    static final LocalDate D1 = LocalDate.of(2026, 7, 9);

    @TempDir
    Path dir;

    ParquetEnrichedRepository enriched;
    ParquetEnrichedRepository etfEnriched;
    ParquetInstrumentsRepository instruments;
    ScreenerStage1Exe stage1;

    @BeforeEach
    void setUp() {
        enriched = new ParquetEnrichedRepository(dir.toString());
        etfEnriched = new ParquetEnrichedRepository(dir.toString(), "kline_etf_enriched");
        instruments = new ParquetInstrumentsRepository(dir.toString());
        stage1 = new ScreenerStage1Exe(enriched, etfEnriched, instruments);
    }

    @Test
    void excludesStButKeepsUnnamedSymbols() {
        seed(enriched, "600001.SH", 10.0);     // 正常
        seed(enriched, "600002.SH", 10.0);     // ST
        seed(enriched, "600003.SH", 10.0);     // *ST
        seed(enriched, "600004.SH", 10.0);     // 名称缺失
        instruments.upsert(List.of(
                row("600001.SH", "演示股份"),
                row("600002.SH", "ST演示"),
                row("600003.SH", "*ST演示二")));

        var result = stage1.select(D1, List.of());

        assertThat(result.candidates()).extracting(c -> c.symbol())
                .as("ST/*ST 排除；无名称的保留（缺料不臆造）")
                .containsExactly("600001.SH", "600004.SH");
    }

    @Test
    void stFilterDoesNotAffectEtfFace() {
        seed(etfEnriched, "510300.SH", 4.0);
        // 即便名称里带 ST（荒谬数据），ETF 面也不套该闸门——ETF 无 ST 概念
        instruments.upsert(List.of(row("510300.SH", "ST沪深300ETF")));

        var result = stage1.select(D1, List.of(), ScreenerStage1Exe.ASSET_ETF);

        assertThat(result.candidates()).extracting(c -> c.symbol()).containsExactly("510300.SH");
    }

    @Test
    void emptyInstrumentsExcludesNothing() {
        seed(enriched, "600001.SH", 10.0);
        seed(enriched, "600002.SH", 10.0);
        // 不写 instruments 文件 → 名称面为空
        var result = stage1.select(D1, List.of());
        assertThat(result.candidates()).hasSize(2);
    }

    private static ParquetInstrumentsRepository.InstrumentRow row(String symbol, String name) {
        return new ParquetInstrumentsRepository.InstrumentRow(symbol, name, symbol.substring(0, 6),
                symbol.endsWith(".SH") ? "SH" : "SZ", "stock");
    }

    // ── M132：market_cap_min / exclude_new_days ──

    @Test
    void excludesBelowMarketCapFloorButKeepsUnknownShares() {
        // 600001: close 10 × 5 亿股 = 50 亿 → 过闸
        // 600002: close 10 × 0.5 亿股 = 5 亿  → 剔除（< 10 亿）
        // 600003: 维表无股本 → 不判定（保留）
        seed(enriched, "600001.SH", 10.0);
        seed(enriched, "600002.SH", 10.0);
        seed(enriched, "600003.SH", 10.0);
        instruments.upsert(List.of(
                rowWithShares("600001.SH", "甲", 5.0e8, "2010-01-04"),
                rowWithShares("600002.SH", "乙", 0.5e8, "2010-01-04"),
                row("600003.SH", "丙")));

        var result = stage1.select(D1, List.of());

        assertThat(result.candidates()).extracting(c -> c.symbol())
                .as("市值不足剔除；股本缺失保留")
                .containsExactly("600001.SH", "600003.SH");
    }

    @Test
    void excludesNewlyListedWithinThirtyDays() {
        // D1 = 2026-07-09；20 天前上市 → 剔除；40 天前 → 保留
        seed(enriched, "600001.SH", 10.0);
        seed(enriched, "600002.SH", 10.0);
        instruments.upsert(List.of(
                rowWithShares("600001.SH", "次新", 5.0e8, "2026-06-19"),
                rowWithShares("600002.SH", "老股", 5.0e8, "2026-05-30")));

        var result = stage1.select(D1, List.of());

        assertThat(result.candidates()).extracting(c -> c.symbol()).containsExactly("600002.SH");
    }

    @Test
    void missingListingDateIsNotFiltered() {
        seed(enriched, "600001.SH", 10.0);
        instruments.upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow("600001.SH", "无上市日",
                        "600001", "SH", "stock", null, 5.0e8)));
        assertThat(stage1.select(D1, List.of()).candidates()).hasSize(1);
    }

    private static ParquetInstrumentsRepository.InstrumentRow rowWithShares(
            String symbol, String name, double totalShares, String listingDate) {
        return new ParquetInstrumentsRepository.InstrumentRow(symbol, name,
                symbol.substring(0, 6), symbol.endsWith(".SH") ? "SH" : "SZ", "stock",
                listingDate, totalShares);
    }

    private static void seed(ParquetEnrichedRepository repo, String symbol, double close) {
        KlineRow raw = new KlineRow(symbol, D1, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, 5.0e7);
        repo.upsert(List.of(EnrichedRow.builder(raw, raw).build()));
    }
}
