package com.cosine.stock.app.regime;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 市场环境计算与查询面（enriched parquet 种子 → recompute → 四查询面）：
 * 聚合计数（涨跌家数/涨停/断板/梯队/晋级率）、4 维子分在位、五档 state、
 * phase 全序重标、合并落档幂等（区间重算只替换区间内行）、空历史诚实 null、
 * 空 enriched 分区 → computed=0。
 */
class RegimeBuilderExeTest {

    @TempDir
    java.nio.file.Path tempDir;

    private static final List<LocalDate> DAYS = tradingDays(LocalDate.of(2026, 3, 2), 30);

    static List<LocalDate> tradingDays(LocalDate from, int count) {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = from;
        while (days.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    private RegimeBuilderExe exe() {
        DataProperties props = new DataProperties();
        props.setDir(tempDir.toAbsolutePath().toString());
        return new RegimeBuilderExe(new ParquetEnrichedRepository(
                tempDir.toAbsolutePath().toString()), props);
    }

    private ParquetEnrichedRepository repo() {
        return new ParquetEnrichedRepository(tempDir.toAbsolutePath().toString());
    }

    /**
     * 两标的 30 日：AAA 平盘缓涨（无板）、BBB 末 4 日 1/2/3/4 连板 + 前一日涨停
     * 后一日不板（断板样本）。价格单边缓涨 → MA20 上方占比可判。
     */
    private void seedEnriched() {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 0; i < DAYS.size(); i++) {
            LocalDate date = DAYS.get(i);
            double closeA = 10.0 + i * 0.05;
            KlineRow a = new KlineRow("AAA.SZ", date, closeA * 0.99, closeA * 1.01,
                    closeA * 0.98, closeA, 1_000_000.0, 8e8);
            rows.add(EnrichedRow.builder(a, a)
                    .streaks(new LimitStreak(0, 0))
                    .turnoverRate(5.0)
                    .build());
            // BBB：i=25..28 连板（streak 1..4，涨停日收=前收×1.1）；i=29 断板（+0.1%）
            double prevB = 20.0;
            for (int k = 0; k < i; k++) {
                prevB = k < 25 ? 20.0 : prevB * 1.1;
            }
            int streak = i >= 25 && i <= 28 ? i - 24 : 0;
            double closeB;
            boolean limitDay = streak >= 1;
            if (limitDay) {
                closeB = prevB * 1.1;
            } else if (i == 29) {
                closeB = prevB * 1.001;   // 断板日：昨涨停今未板
            } else {
                closeB = 20.0;
            }
            KlineRow b = new KlineRow("BBB.SZ", date,
                    limitDay ? prevB * 1.02 : closeB * 0.99,
                    closeB, closeB * 0.99, closeB, 2_000_000.0, 1.6e9);
            rows.add(EnrichedRow.builder(b, b)
                    .streaks(new LimitStreak(streak, 0))
                    .turnoverRate(8.0)
                    .build());
            if (rows.size() >= 40) {
                repo().upsert(rows);
                rows.clear();
            }
        }
        if (!rows.isEmpty()) {
            repo().upsert(rows);
        }
    }

    @Test
    void recomputeAggregatesCountsAndPersistsQueryableHistory() {
        seedEnriched();
        RegimeBuilderExe exe = exe();
        var result = exe.recompute(null, null);
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat((int) result.get("computed")).isEqualTo(30);
        assertThat((int) result.get("phase_days")).isEqualTo(30);
        assertThat((int) result.get("mainline_rows")).isZero();
        // /latest：聚合值抽验（末日 = i=29：BBB 断板 1 家、AAA 涨 1 家）
        var latest = exe.latestQuery();
        assertThat(latest.get("row")).isNotNull();
        @SuppressWarnings("unchecked")
        var row = (java.util.Map<String, Object>) latest.get("row");
        assertThat(LocalDate.parse(String.valueOf(row.get("date")))).isEqualTo(DAYS.get(29));
        // 末日涨家：AAA +0.5% 与 BBB 断板日 +0.1% 均为涨 → 2 家（首日无前值不计）
        assertThat((int) row.get("up_count")).isEqualTo(2);
        // 末日 BBB 断板（昨涨停今不板）→ broken_limit=1、limit_up=0
        assertThat((int) row.get("limit_up")).isZero();
        assertThat((int) row.get("broken_limit")).isEqualTo(1);
        // 梯队：末日 BBB streak=0 → height 应取自当日（0）……但 max_consecutive 是当日值
        assertThat((int) row.get("max_consecutive")).isZero();
        // 4 维子分在位（0-100）
        assertThat((int) row.get("profit_score")).isBetween(0, 100);
        assertThat((int) row.get("speculation_score")).isBetween(0, 100);
        assertThat((int) row.get("resilience_score")).isBetween(0, 100);
        assertThat((int) row.get("trend_score")).isBetween(0, 100);
        // index_pct 诚实恒 0（无指数面）
        assertThat(((Number) row.get("index_pct")).doubleValue()).isZero();
        // phase 已重标（6 相词汇内）
        assertThat(String.valueOf(row.get("phase")))
                .isIn("ice", "ignite", "rally", "climax", "ebb", "repair");
        // /history：全量 30 行 + 日期窗口过滤
        var history = exe.historyQuery(null, null, 120);
        assertThat((int) history.get("total")).isEqualTo(30);
        var windowed = exe.historyQuery(DAYS.get(10), DAYS.get(15), 120);
        assertThat((int) windowed.get("total")).isEqualTo(6);
        var recent = exe.historyQuery(null, null, 5);
        assertThat((int) recent.get("total")).isEqualTo(5);
        // /states：30 日分布（days=30）
        var states = exe.statesQuery(60);
        assertThat((int) states.get("days")).isEqualTo(30);
        assertThat((List<?>) states.get("distribution")).isNotEmpty();
        // /phases：段合段连续（days 总和=30，标签在 6 相内）
        var phases = exe.phasesQuery(null, null);
        int totalDays = 0;
        for (Object segObj : (List<?>) phases.get("segments")) {
            @SuppressWarnings("unchecked")
            var seg = (java.util.Map<String, Object>) segObj;
            assertThat(String.valueOf(seg.get("phase")))
                    .isIn("ice", "ignite", "rally", "climax", "ebb", "repair");
            totalDays += (int) seg.get("days");
            assertThat((List<?>) seg.get("top_mainlines")).isEmpty();
        }
        assertThat(totalDays).isEqualTo(30);
    }

    @Test
    void recomputeWithStartWarmsUpIndicators() {
        seedEnriched();
        RegimeBuilderExe exe = exe();
        // 区间模式（后 10 日）：ma20 需预热 → 首区间日 above_ma20_pct 仍可算
        var result = exe.recompute(DAYS.get(20), null);
        assertThat((int) result.get("computed")).isEqualTo(10);
        var history = exe.historyQuery(null, null, 120);
        // 区间重算只保留区间内行（全量从未跑过 → 恰 10 行）
        assertThat((int) history.get("total")).isEqualTo(10);
        @SuppressWarnings("unchecked")
        var rows = (List<java.util.Map<String, Object>>) history.get("rows");
        assertThat(LocalDate.parse(String.valueOf(rows.get(0).get("date"))))
                .isEqualTo(DAYS.get(20));
        // 首区间日的 MA20 上方占比 > 0（warmup 前缀生效——AAA 全程缓涨在 MA20 上方）
        assertThat(((Number) rows.get(0).get("above_ma20_pct")).doubleValue()).isPositive();
    }

    @Test
    void recomputeMergesWithExistingHistoryOutsideRange() {
        seedEnriched();
        RegimeBuilderExe exe = exe();
        exe.recompute(null, null);
        // 全量落档后区间重算不丢区间外行
        var result = exe.recompute(DAYS.get(25), null);
        assertThat((int) result.get("computed")).isEqualTo(5);
        var history = exe.historyQuery(null, null, 120);
        assertThat((int) history.get("total")).isEqualTo(30);
    }

    @Test
    void emptyDataComputesZeroAndQueriesStayHonest() {
        RegimeBuilderExe exe = exe();
        // 无 enriched 分区：recompute 空（computed=0），查询面诚实空/null
        var result = exe.recompute(null, null);
        assertThat((int) result.get("computed")).isZero();
        assertThat(exe.latestQuery().get("row")).isNull();
        assertThat((int) exe.historyQuery(null, null, 120).get("total")).isZero();
        assertThat((int) exe.statesQuery(60).get("days")).isZero();
        assertThat((int) exe.phasesQuery(null, null).get("total")).isZero();
    }

    @Test
    void limitUpCountsLandInLadderFields() {
        seedEnriched();
        RegimeBuilderExe exe = exe();
        exe.recompute(null, null);
        // i=27（BBB 3 连板日）：limit_up=1、max_consecutive=3、ge3=1、promoPool≥1
        var history = exe.historyQuery(DAYS.get(27), DAYS.get(27), 120);
        @SuppressWarnings("unchecked")
        var rows = (List<java.util.Map<String, Object>>) history.get("rows");
        var day = rows.getFirst();
        assertThat((int) day.get("limit_up")).isEqualTo(1);
        assertThat((int) day.get("max_consecutive")).isEqualTo(3);
        assertThat((int) day.get("ge3_count")).isEqualTo(1);
        assertThat((int) day.get("ge2_count")).isEqualTo(1);
        // 连板第 3 日（streak=3，前日 streak=2 → 3=2+1 晋级成功；池=BBB 1 家 <10 → null）
        assertThat(day.get("promo_rate")).isNull();
        assertThat((int) day.get("promo_pool")).isEqualTo(1);
    }
}
