package com.cosine.stock.testfix;

import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.indicator.TrendBasicIndicatorCalculator;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票02 实逻辑 golden：domain 趋势/基础族指标计算器
 * （{@link TrendBasicIndicatorCalculator}）对拍 vendored TSP
 * {@code compute_enriched} 真跑产出的指标期望切片
 * （expected/indicators/part.parquet，生成脚本 {@code scripts/testfix/generate-fixtures.py}）。
 *
 * <p>被测管道（逐 symbol）：seed 原始日K → 停牌过滤（TSP filter_halt_days 同语义，
 * 种子实测无停牌行）→ 前复权（M1 票14 ForwardAdjustmentCalculator，因子含窗口内
 * ≥10 次除权事件——复权边界被真实行使：指标在复权价上计算）→ 趋势/基础族 8 列。
 *
 * <p>对拍列（TSP pipeline.compute_indicators 逐列镜像）：
 * ma5/10/20/30/60（复权 close 简单均线）、vol_ma5（含当日 5 日均量）、
 * vol_ratio_5d（今日量 / <b>前</b> 5 日均量，不含当日）、change_pct（复权价日涨跌幅）。
 * <b>冷启动口径</b>：TSP 源数据 kline_daily 恰始于窗口首日，期望切片同源冷启动计算
 * （生成脚本已复核重算基础列 == 真实落盘切片）——窗口头部 null（maN 未满窗等）
 * 本身参与比对（NaN/null 等价 + 浮点相对容差由 {@link GoldenCompare} 承载），
 * 20 标的 × 241 交易日全量逐列逐行，无跳行。
 */
class TrendBasicIndicatorGoldenTest {

    static GoldenTable expected;
    static List<KlineRow> rawRows;
    static List<AdjustmentFactor> factors;

    @BeforeAll
    static void load() {
        expected = Fixtures.expectedIndicators();
        rawRows = Fixtures.seedKline();
        factors = Fixtures.adjFactors();
    }

    @Test
    void trendBasicIndicatorColumnsMatchTspComputeEnriched() {
        Map<String, List<KlineRow>> bySymbol = new HashMap<>();
        for (KlineRow row : rawRows) {
            bySymbol.computeIfAbsent(row.symbol(), s -> new ArrayList<>()).add(row);
        }
        Map<String, List<AdjustmentFactor>> factorsBySymbol = new HashMap<>();
        for (AdjustmentFactor f : factors) {
            factorsBySymbol.computeIfAbsent(f.symbol(), s -> new ArrayList<>()).add(f);
        }

        GoldenTable.Builder actual = GoldenTable.builder(Fixtures.INDICATOR_COLUMNS);
        for (Map.Entry<String, List<KlineRow>> e : bySymbol.entrySet()) {
            String symbol = e.getKey();
            List<KlineRow> rows = e.getValue();   // seedKline 已按 date 升序
            List<KlineRow> effective = HaltDayFilter.filter(rows);
            List<KlineRow> adjusted = ForwardAdjustmentCalculator.forwardAdjust(
                    effective, factorsBySymbol.getOrDefault(symbol, List.of()));
            List<TrendBasicIndicators> indicators = TrendBasicIndicatorCalculator.compute(adjusted);

            for (int i = 0; i < adjusted.size(); i++) {
                KlineRow row = adjusted.get(i);
                TrendBasicIndicators ind = indicators.get(i);
                actual.row(Fixtures.key(symbol, row.date()),
                        symbol, row.date(),
                        ind.ma5(), ind.ma10(), ind.ma20(), ind.ma30(), ind.ma60(),
                        ind.volMa5(), ind.volRatio5d(), ind.changePct());
            }
        }

        // 覆盖锚点：期望切片全量键覆盖（种子无停牌行——无行被过滤丢弃）
        assertThat(rawRows).hasSize(expected.rowCount());
        GoldenCompare.assertMatches(expected, actual.build());
    }

    /** 期望切片确含窗口头部 ramp-up null（冷启动口径行使：非全 null 列、null 数量正确）。 */
    @Test
    void expectedFixtureCarriesColdStartRampUpNulls() {
        long changePctNulls = expected.keys().stream()
                .filter(k -> expected.value(k, "change_pct") == null).count();
        long ma60Nulls = expected.keys().stream()
                .filter(k -> expected.value(k, "ma60") == null).count();
        long ma60NonNull = expected.keys().stream()
                .filter(k -> expected.value(k, "ma60") != null).count();
        // 每标的首行 change_pct null（20 标的）；ma60 头部 59 行 null/标的
        assertThat(changePctNulls).isEqualTo(20);
        assertThat(ma60Nulls).isEqualTo(20 * 59);
        assertThat(ma60NonNull).isGreaterThan(0);
    }

    /** 复权边界行使锚点：窗口内除权事件 ≥10（指标在复权价上计算非空转）。 */
    @Test
    void seedCoversAdjustmentEventsExercisingAdjustedComputation() {
        LocalDate windowFirst = rawRows.get(0).date();
        LocalDate windowLast = rawRows.get(rawRows.size() - 1).date();
        long inWindow = factors.stream()
                .filter(f -> !f.tradeDate().isBefore(windowFirst)
                        && !f.tradeDate().isAfter(windowLast))
                .count();
        assertThat(inWindow).isGreaterThanOrEqualTo(10);
    }
}
