package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * M16-P2 基准族指标单测：对齐日剔除（缺口不插值）、样本不足全 null、
 * beta/超额/跟踪误差/信息比率口径。
 */
class BenchmarkMetricsTest {

    private static Map<String, Double> bench(Map<String, Double> pairs) {
        return new LinkedHashMap<>(pairs);
    }

    private static String date(int i) {
        // 2026-01-01 起按日生成，保证字典序单调
        return java.time.LocalDate.parse("2026-01-01").plusDays(i).toString();
    }

    @Test
    void insufficientCoverageYieldsNullsButReportsCoverage() {
        List<String> dates = new ArrayList<>();
        List<Double> navs = new ArrayList<>();
        Map<String, Double> bench = new LinkedHashMap<>();
        for (int i = 0; i < 10; i++) {
            dates.add(date(i));
            navs.add(100.0 + i);
            bench.put(date(i), 3000.0 + i);
        }
        SimStats.BenchmarkMetrics m = BenchmarkMetrics.compute(dates, navs, bench);
        assertThat(m.coverageDays()).isEqualTo(10);
        assertThat(m.benchmarkReturn()).isNull();
        assertThat(m.excessReturn()).isNull();
        assertThat(m.beta()).isNull();
        assertThat(m.trackingError()).isNull();
        assertThat(m.informationRatio()).isNull();
    }

    @Test
    void gapDaysAreDroppedNotInterpolated() {
        List<String> dates = new ArrayList<>();
        List<Double> navs = new ArrayList<>();
        Map<String, Double> bench = new LinkedHashMap<>();
        for (int i = 0; i < 30; i++) {
            dates.add(date(i));
            navs.add(100.0 + i);
            if (i % 3 != 0) {          // 每 3 天缺 1 天指数数据
                bench.put(date(i), 3000.0 + i * 2);
            }
        }
        SimStats.BenchmarkMetrics m = BenchmarkMetrics.compute(dates, navs, bench);
        // 30 天中 20 天有指数 → 恰好达 MIN_ALIGN_DAYS
        assertThat(m.coverageDays()).isEqualTo(20);
        assertThat(m.beta()).isNotNull();
    }

    @Test
    void betaOneWhenNavTracksBenchmarkExactly() {
        List<String> dates = new ArrayList<>();
        List<Double> navs = new ArrayList<>();
        Map<String, Double> bench = new LinkedHashMap<>();
        double nav = 100.0;
        double idx = 3000.0;
        for (int i = 0; i < 40; i++) {
            double step = (i % 5 == 0) ? 0.01 : (i % 7 == 0 ? -0.008 : 0.003);
            nav *= (1 + step);
            idx *= (1 + step);
            dates.add(date(i));
            navs.add(nav);
            bench.put(date(i), idx);
        }
        SimStats.BenchmarkMetrics m = BenchmarkMetrics.compute(dates, navs, bench);
        assertThat(m.coverageDays()).isEqualTo(40);
        assertThat(m.beta()).isCloseTo(1.0, within(0.01));
        assertThat(m.excessReturn()).isCloseTo(0.0, within(1e-6));
        // 完全跟踪 → 逐日差恒 0 → 跟踪误差 0 → IR 不可定义（null，非 0/无穷）
        assertThat(m.trackingError()).isNull();
        assertThat(m.informationRatio()).isNull();
    }

    @Test
    void nonPositiveValuesAreExcludedFromAlignment() {
        List<String> dates = new ArrayList<>();
        List<Double> navs = new ArrayList<>();
        Map<String, Double> bench = new LinkedHashMap<>();
        for (int i = 0; i < 30; i++) {
            dates.add(date(i));
            navs.add(i == 0 ? 100.0 : 100.0 + i);
            bench.put(date(i), i == 5 ? 0.0 : 3000.0 + i);   // 非正收盘剔除
        }
        SimStats.BenchmarkMetrics m = BenchmarkMetrics.compute(dates, navs, bench);
        assertThat(m.coverageDays()).isEqualTo(29);
    }

    @Test
    void zeroBenchmarkVarianceYieldsNullBeta() {
        List<String> dates = new ArrayList<>();
        List<Double> navs = new ArrayList<>();
        Map<String, Double> bench = new LinkedHashMap<>();
        for (int i = 0; i < 30; i++) {
            dates.add(date(i));
            navs.add(100.0 + (i % 3));     // 有波动
            bench.put(date(i), 3000.0);    // 指数零波动
        }
        SimStats.BenchmarkMetrics m = BenchmarkMetrics.compute(dates, navs, bench);
        assertThat(m.coverageDays()).isEqualTo(30);
        assertThat(m.beta()).isNull();
        assertThat(m.benchmarkReturn()).isEqualTo(0.0);
    }
}
