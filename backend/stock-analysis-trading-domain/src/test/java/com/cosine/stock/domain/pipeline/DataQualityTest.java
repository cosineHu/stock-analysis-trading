package com.cosine.stock.domain.pipeline;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 数据质量纯域逻辑（票15）：缺失率/差异率基点换算、异常值判定
 * （板块涨跌停 + 1% 容差、量为0价变）、阈值告警。
 */
class DataQualityTest {

    static final LocalDate D = LocalDate.of(2026, 9, 4);   // 周五

    @Test
    void missingRateBpsCountsExpectedButAbsent() {
        // 应到 4 只、实到 3 只 → 缺失 1/4 = 2500bps
        var metrics = DataQuality.evaluate(
                Set.of("600519.SH", "000001.SZ", "300750.SZ", "688981.SH"),
                Set.of("600519.SH", "000001.SZ", "300750.SZ"),
                List.of(), D, 0, 0);
        assertThat(metrics.missingRateBps()).isEqualTo(2500);
        assertThat(metrics.missingSymbols()).containsExactly("688981.SH");
        assertThat(metrics.expectedSymbols()).isEqualTo(4);
        assertThat(metrics.presentSymbols()).isEqualTo(3);
    }

    @Test
    void missingRateZeroWhenNoExpected() {
        // 冷启动无预期标的 → 0（无预期 ≠ 满缺失）
        assertThat(DataQuality.rateBps(0, 0)).isZero();
        var metrics = DataQuality.evaluate(Set.of(), Set.of(), List.of(), D, 0, 0);
        assertThat(metrics.missingRateBps()).isZero();
    }

    @Test
    void dualDiffRateBpsFromRecentDiscrepancyBatch() {
        assertThat(DataQuality.rateBps(1, 4)).isEqualTo(2500);
        var metrics = DataQuality.evaluate(Set.of("600519.SH"), Set.of("600519.SH"),
                List.of(), D, 1, 4);
        assertThat(metrics.dualDiffRateBps()).isEqualTo(2500);
        assertThat(metrics.dualDiffExceeded()).isEqualTo(1);
        assertThat(metrics.dualDiffTotal()).isEqualTo(4);
    }

    @Test
    void mainBoardMoveBeyondLimitPlusToleranceIsAnomaly() {
        // 主板 10% + 1% 容差：11.5% 越界；10.5% 容差内不越界
        var anomalies = DataQuality.anomalies(List.of(
                new DataQuality.DailyMove("600519.SH", 10.0, 11.15, 1.0, false),   // 11.5% > 11%
                new DataQuality.DailyMove("000001.SZ", 10.0, 11.05, 1.0, false)),  // 10.5% ≤ 11%
                D);
        assertThat(anomalies).hasSize(1);
        assertThat(anomalies.get(0)).startsWith("600519.SH");
    }

    @Test
    void growthBoardUsesTwentyPercentLimit() {
        // 创业板 300xxx：20% + 1% 容差；15% 变动不越界（主板口径下会越界）
        var anomalies = DataQuality.anomalies(List.of(
                new DataQuality.DailyMove("300750.SZ", 10.0, 11.5, 1.0, false)),  // 15%
                D);
        assertThat(anomalies).isEmpty();

        // 21.5% 越界
        assertThat(DataQuality.anomalies(List.of(
                new DataQuality.DailyMove("300750.SZ", 10.0, 12.15, 1.0, false)), D))
                .hasSize(1);
    }

    @Test
    void legacyMainBoardStUsesFivePercentLimitBeforeChangeDate() {
        // 2026-07-06 前主板 ST 5% + 1% = 6%：8% 变动越界
        var anomalies = DataQuality.anomalies(List.of(
                new DataQuality.DailyMove("600000.SH", 10.0, 10.8, 1.0, true)),
                LocalDate.of(2026, 6, 1));
        assertThat(anomalies).hasSize(1);
        // 同标的非 ST（10% 口径）不越界
        assertThat(DataQuality.anomalies(List.of(
                new DataQuality.DailyMove("600000.SH", 10.0, 10.8, 1.0, false)),
                LocalDate.of(2026, 6, 1))).isEmpty();
    }

    @Test
    void zeroVolumeWithPriceChangeIsAnomaly() {
        // 量为 0 且价变 → 异常；量为 0 但价不变 → 正常（停牌口径）
        var anomalies = DataQuality.anomalies(List.of(
                new DataQuality.DailyMove("600519.SH", 10.0, 10.02, 0.0, false),
                new DataQuality.DailyMove("000001.SZ", 10.0, 10.0, 0.0, false)),
                D);
        assertThat(anomalies).hasSize(1);
        assertThat(anomalies.get(0)).startsWith("600519.SH").contains("zero volume");
        // volume 缺失（null）且价变：同样异常
        assertThat(DataQuality.anomalies(List.of(
                new DataQuality.DailyMove("688981.SH", 10.0, 10.3, null, false)), D))
                .hasSize(1);
    }

    @Test
    void invalidPrevCloseIsSkippedNotFabricated() {
        // 前收 ≤ 0：成分非法，不计异常（不造数）
        assertThat(DataQuality.anomalies(List.of(
                new DataQuality.DailyMove("600519.SH", 0.0, 99.0, 1.0, false)), D))
                .isEmpty();
    }

    @Test
    void thresholdsAlertOnlyWhenExceeded() {
        var ok = new DataQuality.Metrics(500, 1000, 50, 10, 9, 1, 2, List.of(), List.of());
        assertThat(DataQuality.exceededThresholds(ok,
                new DataQuality.Thresholds(500, 1000, 50))).isEmpty();   // 等于阈值不告警

        var bad = new DataQuality.Metrics(501, 1001, 51, 10, 5, 2, 2,
                List.of("a", "b", "c", "d", "e"), List.of("x", "y"));
        var alerts = DataQuality.exceededThresholds(bad,
                new DataQuality.Thresholds(500, 1000, 50));
        assertThat(alerts).hasSize(3);
        assertThat(alerts.get(0)).contains("missing-rate 501bps");
        assertThat(alerts.get(1)).contains("dual-diff-rate 1001bps");
        assertThat(alerts.get(2)).contains("anomaly-count 51");
    }
}
