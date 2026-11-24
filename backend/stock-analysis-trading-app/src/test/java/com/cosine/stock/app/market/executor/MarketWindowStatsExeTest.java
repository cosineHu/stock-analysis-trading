package com.cosine.stock.app.market.executor;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * M129：总览窗口统计（60 日收盘极值 + 5 日量比）无容器单测。
 *
 * <p>锁定三件事：①窗口足 60 行时新高/新低按 close 对 high_60d/low_60d 计数、
 * 量比取「今日量 / 前 5 日均量」；②窗口不足 → 全 0 且均量比回落上游默认 1
 * （不是本仓补零，是上游无数据分支同形）；③当日停牌（无有效 bar）的标的不参与。
 */
class MarketWindowStatsExeTest {

    static final LocalDate D0 = LocalDate.of(2026, 1, 1);

    @TempDir
    Path dataDir;

    ParquetEnrichedRepository enrichedRepo;
    MarketWindowStatsExe exe;

    @BeforeEach
    void setUp() {
        enrichedRepo = new ParquetEnrichedRepository(dataDir.toString());
        exe = new MarketWindowStatsExe(enrichedRepo);
    }

    @Test
    void sixtyDayWindowCountsExtremesAndVolumeRatios() {
        // A：9 起、末日 11 → 收盘即 60 日最高；末日量 4 倍前置均量
        // B：25 起、末日 19 → 收盘即 60 日最低；末日量 5 倍
        // C：29/31 交替、末日 30 → 介于极值之间；末日量 1 倍
        for (int i = 0; i <= 60; i++) {
            LocalDate d = D0.plusDays(i);
            boolean last = i == 60;
            seed(d, "600001.SH", last ? 11.0 : (i == 59 ? 10.0 : 9.0), last ? 4e6 : 1e6);
            seed(d, "600002.SH", last ? 19.0 : (i == 59 ? 20.0 : 25.0), last ? 5e6 : 1e6);
            seed(d, "600003.SH", last ? 30.0 : (i % 2 == 0 ? 29.0 : 31.0), 1e6);
        }

        var stats = exe.stats(D0.plusDays(60), Set.of("600001.SH", "600002.SH", "600003.SH"));

        assertThat(stats.newHigh()).isEqualTo(1);
        assertThat(stats.newLow()).isEqualTo(1);
        assertThat(stats.volRatioCount()).isEqualTo(3);
        assertThat(stats.highVolRatioCount()).isEqualTo(2);
        assertThat(stats.avgVolRatio()).isEqualTo((4 + 5 + 1) / 3.0, within(1e-9));
        // 同一 asOf 二次调用命中缓存（live 集对同一分区是确定值，缓存键=asOf）
        assertThat(exe.stats(D0.plusDays(60), Set.of("600001.SH", "600002.SH", "600003.SH")))
                .isEqualTo(stats);
    }

    @Test
    void insufficientWindowYieldsUpstreamEmptyBranch() {
        for (int i = 0; i <= 4; i++) {
            seed(D0.plusDays(i), "600001.SH", 10.0 + i, 1e6);
        }
        var stats = exe.stats(D0.plusDays(4), Set.of("600001.SH"));
        assertThat(stats.newHigh()).isZero();
        assertThat(stats.newLow()).isZero();
        assertThat(stats.volRatioCount()).isZero();
        assertThat(stats.avgVolRatio()).isEqualTo(1.0, within(1e-9));
    }

    @Test
    void haltedLastDayIsNotCounted() {
        for (int i = 0; i <= 60; i++) {
            LocalDate d = D0.plusDays(i);
            if (i == 60) {
                // 当日停牌：open=high=0（HaltDayFilter 判据一）
                enrichedRepo.upsert(List.of(EnrichedRow.builder(
                                new KlineRow("600001.SH", d, 0, 0, 0, 11.0, 0.0, 0.0),
                                new KlineRow("600001.SH", d, 0, 0, 0, 11.0, 0.0, 0.0))
                        .streaks(new LimitStreak(0, 0)).build()));
            } else {
                seed(d, "600001.SH", 9.0 + i * 0.01, 1e6);
            }
        }
        var stats = exe.stats(D0.plusDays(60), Set.of("600001.SH"));
        assertThat(stats.newHigh()).isZero();
        assertThat(stats.newLow()).isZero();
        assertThat(stats.volRatioCount()).isZero();
    }

    @Test
    void noAsOfOrNoSymbolsReturnsEmptyShape() {
        assertThat(exe.stats(null, Set.of("600001.SH"))).isEqualTo(MarketWindowStatsExe.WindowStats.empty());
        assertThat(exe.stats(D0, Set.of())).isEqualTo(MarketWindowStatsExe.WindowStats.empty());
    }

    private void seed(LocalDate date, String symbol, double close, double volume) {
        KlineRow bar = new KlineRow(symbol, date, close * 0.995, close * 1.005,
                close * 0.99, close, volume, volume * close);
        List<EnrichedRow> rows = new ArrayList<>();
        rows.add(EnrichedRow.builder(bar, bar).streaks(new LimitStreak(0, 0)).build());
        enrichedRepo.upsert(rows);
    }
}
