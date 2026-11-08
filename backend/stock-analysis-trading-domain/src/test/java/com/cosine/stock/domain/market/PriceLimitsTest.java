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

    // ── 302 前缀 + 创业板注册制回溯（上游 _GEM_PREFIXES / GEM_20PCT_LIMIT_START_DATE） ── */

    @Test
    void gem302PrefixIsGrowthBoard() {
        assertThat(PriceLimits.boardLimitPct("302001.SZ")).isEqualTo(0.20);
        assertThat(PriceLimits.isGem("302001.SZ")).isTrue();
        assertThat(PriceLimits.isGem("300001.SZ")).isTrue();
        assertThat(PriceLimits.isGem("600000.SH")).isFalse();
    }

    @Test
    void gemPreRegistrationFallsBackToMainBoardLimit() {
        LocalDate before = LocalDate.of(2020, 8, 21);   // 改革首日 2020-08-24 前
        LocalDate on = LocalDate.of(2020, 8, 24);
        LocalDate after = LocalDate.of(2020, 8, 25);
        // 回溯：创业板改革前与主板同 10%
        assertThat(PriceLimits.priceLimitPct("300750.SZ", before, false)).isEqualTo(0.10);
        assertThat(PriceLimits.priceLimitPct("302001.SZ", before, false)).isEqualTo(0.10);
        assertThat(PriceLimits.priceLimitPct("300750.SZ", on, false)).isEqualTo(0.20);
        assertThat(PriceLimits.priceLimitPct("300750.SZ", after, false)).isEqualTo(0.20);
        // 回溯口径下创业板 ST 取主板 legacy 5%（上游 numpy_gem_pre_registration_vector）
        assertThat(PriceLimits.priceLimitPct("300750.SZ", before, true)).isEqualTo(0.05);
        // 科创板不受创业板改革影响
        assertThat(PriceLimits.priceLimitPct("688981.SH", before, false)).isEqualTo(0.20);
    }

    // ── 注册制新股上市初期无涨跌幅窗口（上游 no_limit_window_days / is_no_limit_day） ── */

    @Test
    void noLimitWindowDaysByBoardAndListingDate() {
        // 创业板：2020-08-24 注册制首批起 5 个交易日
        assertThat(PriceLimits.noLimitWindowDays("301001.SZ", LocalDate.of(2020, 8, 25)))
                .isEqualTo(5);
        assertThat(PriceLimits.noLimitWindowDays("300001.SZ", LocalDate.of(2020, 8, 24)))
                .isEqualTo(5);
        // 改革前上市的老股不适用
        assertThat(PriceLimits.noLimitWindowDays("300001.SZ", LocalDate.of(2015, 1, 1)))
                .isZero();
        // 科创板：2019-07-22 开板即注册制
        assertThat(PriceLimits.noLimitWindowDays("688001.SH", LocalDate.of(2019, 7, 22)))
                .isEqualTo(5);
        assertThat(PriceLimits.noLimitWindowDays("688001.SH", LocalDate.of(2018, 1, 1)))
                .isZero();
        // 沪深主板：2023-02-17 全面注册制起
        assertThat(PriceLimits.noLimitWindowDays("600001.SH", LocalDate.of(2023, 2, 17)))
                .isEqualTo(5);
        assertThat(PriceLimits.noLimitWindowDays("000001.SZ", LocalDate.of(2023, 2, 16)))
                .isZero();
        // 北交所：2021-11-15 开市起仅上市首日
        assertThat(PriceLimits.noLimitWindowDays("920001.BJ", LocalDate.of(2021, 11, 15)))
                .isEqualTo(1);
        assertThat(PriceLimits.noLimitWindowDays("430047.BJ", LocalDate.of(2020, 1, 1)))
                .isZero();
        // 无上市日 → 不适用
        assertThat(PriceLimits.noLimitWindowDays("301001.SZ", null)).isZero();
    }

    @Test
    void isNoLimitDayGatedByDayRank() {
        String sym = "301001.SZ";
        LocalDate listing = LocalDate.of(2020, 8, 25);
        // 上市首日 rank=1 → 窗口内；rank=5 边界内；rank=6 窗口外
        assertThat(PriceLimits.isNoLimitDay(sym, listing, listing, 1)).isTrue();
        assertThat(PriceLimits.isNoLimitDay(sym, listing, listing.plusDays(7), 5)).isTrue();
        assertThat(PriceLimits.isNoLimitDay(sym, listing, listing.plusDays(8), 6)).isFalse();
        // 行情日早于上市日（脏行）不判窗口
        assertThat(PriceLimits.isNoLimitDay(sym, listing, listing.minusDays(1), 1)).isFalse();
        // 老股（窗口 0）恒 false
        assertThat(PriceLimits.isNoLimitDay("300001.SZ", LocalDate.of(2015, 1, 1),
                LocalDate.of(2015, 1, 2), 1)).isFalse();
    }
}
