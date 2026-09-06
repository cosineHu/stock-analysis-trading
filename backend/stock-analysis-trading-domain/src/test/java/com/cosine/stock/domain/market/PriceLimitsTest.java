package com.cosine.stock.domain.market;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 涨跌停价计算（整数分半进位口径，对拍 TSP price_limits.py / minute_replay.py）。
 */
class PriceLimitsTest {

    @Test
    void boardLimitPct() {
        assertThat(PriceLimits.boardLimitPct("600519.SH")).isEqualTo(0.10);  // 主板
        assertThat(PriceLimits.boardLimitPct("000001.SZ")).isEqualTo(0.10);
        assertThat(PriceLimits.boardLimitPct("300750.SZ")).isEqualTo(0.20);  // 创业板
        assertThat(PriceLimits.boardLimitPct("301128.SZ")).isEqualTo(0.20);
        assertThat(PriceLimits.boardLimitPct("688981.SH")).isEqualTo(0.20);  // 科创板
        assertThat(PriceLimits.boardLimitPct("689009.SH")).isEqualTo(0.20);
        assertThat(PriceLimits.boardLimitPct("430047.BJ")).isEqualTo(0.30);  // 北交所
    }

    @Test
    void riskWarningNameDetection() {
        assertThat(PriceLimits.isRiskWarningName("贵州茅台")).isFalse();
        assertThat(PriceLimits.isRiskWarningName("ST平安")).isTrue();
        assertThat(PriceLimits.isRiskWarningName("*st 海投")).isTrue();
        assertThat(PriceLimits.isRiskWarningName(null)).isFalse();
    }

    @Test
    void mainBoardStLegacy5PctBeforeChangeDate() {
        LocalDate before = LocalDate.of(2026, 7, 5);
        LocalDate on = LocalDate.of(2026, 7, 6);   // TSP: 2026-07-06 起 5%→10%

        assertThat(PriceLimits.priceLimitPct("600519.SH", before, true)).isEqualTo(0.05);
        assertThat(PriceLimits.priceLimitPct("600519.SH", on, true)).isEqualTo(0.10);
        assertThat(PriceLimits.priceLimitPct("600519.SH", before, false)).isEqualTo(0.10);
    }

    @Test
    void stOnNonMainBoardUnaffected() {
        // 创业板 ST 仍是 20%
        assertThat(PriceLimits.priceLimitPct("300750.SZ", LocalDate.of(2026, 1, 1), true))
                .isEqualTo(0.20);
    }

    @Test
    void limitPriceIntegerCentHalfUp() {
        // 基本例：10.00 × 1.1 = 11.00
        assertThat(PriceLimits.limitPrice(10.00, 0.10, true)).isEqualTo(11.00);
        assertThat(PriceLimits.limitPrice(10.00, 0.10, false)).isEqualTo(9.00);
        // 半进位：9.87 × 1.1 = 10.857 → 10.86
        assertThat(PriceLimits.limitPrice(9.87, 0.10, true)).isEqualTo(10.86);
        // 5.55 × 1.1 = 6.105 → 半进位 6.11
        assertThat(PriceLimits.limitPrice(5.55, 0.10, true)).isEqualTo(6.11);
        // 20% 档：100.00 × 1.2 = 120.00；跌停 100 × 0.8 = 80.00
        assertThat(PriceLimits.limitPrice(100.00, 0.20, true)).isEqualTo(120.00);
        assertThat(PriceLimits.limitPrice(100.00, 0.20, false)).isEqualTo(80.00);
        // 5% 档：3.33 × 1.05 = 3.4965 → 3.50
        assertThat(PriceLimits.limitPrice(3.33, 0.05, true)).isEqualTo(3.50);
    }
}
