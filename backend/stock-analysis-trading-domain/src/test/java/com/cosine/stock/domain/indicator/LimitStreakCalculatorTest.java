package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 连板/连跌计数器单元测试（票 M2-02；逻辑自 testfix 票01 golden 测试上收为 domain 纯类）。
 *
 * <p>口径 = TSP pipeline.compute_limit_signals 读取侧镜像：
 * 昨参考价（除权日=复权比变化 &gt; 1e-6 时用前复权昨收，否则原始昨收）、
 * PriceLimits 生效涨跌幅（主板 10% / 创业板+科创板 20% / 北交所 30%，
 * 主板 ST 2026-07-06 前 5% 历史口径）、±0.005 触板容差、
 * 触板 +1 / 未触板清零、首行无昨收不计。
 */
class LimitStreakCalculatorTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);

    private static KlineRow row(String symbol, LocalDate date, double close) {
        double open = close * 0.98;
        return new KlineRow(symbol, date, open, close, open, close, 1000.0, 1e6);
    }

    @Test
    void mainBoardTenPercentToleranceAndStreakCounting() {
        String sym = "600000.SH";
        List<KlineRow> rows = List.of(
                row(sym, D0, 10.00),
                row(sym, D0.plusDays(1), 10.995),      // 涨停价 11.00，10.995 ≥ 10.995 容差边缘触板
                row(sym, D0.plusDays(2), 10.99),       // 昨收 10.995 → 涨停 12.09，远未触板
                row(sym, D0.plusDays(3), 12.10),       // 昨收 10.99 → 理论涨停 12.09 → 12.10 触板
                row(sym, D0.plusDays(4), 13.31),       // 昨收 12.10 → 理论涨停 13.31 → 触板
                row(sym, D0.plusDays(5), 13.00));      // 回落清零
        List<LimitStreak> out = LimitStreakCalculator.streaks(rows, List.of(), false);

        assertThat(out.get(0).ups()).isZero();
        assertThat(out.get(1).ups()).isEqualTo(1);
        assertThat(out.get(2).ups()).isZero();
        assertThat(out.get(3).ups()).isEqualTo(1);
        assertThat(out.get(4).ups()).isEqualTo(2);
        assertThat(out.get(5).ups()).isZero();
    }

    @Test
    void limitDownCounts() {
        String sym = "600000.SH";
        List<KlineRow> rows = List.of(
                row(sym, D0, 10.00),
                row(sym, D0.plusDays(1), 9.00),        // 跌停价 9.00 → 9.00 ≤ 9.005 触板
                row(sym, D0.plusDays(2), 8.10),        // 连续跌停
                row(sym, D0.plusDays(3), 8.50));       // 回升清零
        List<LimitStreak> out = LimitStreakCalculator.streaks(rows, List.of(), false);
        assertThat(out.get(1).downs()).isEqualTo(1);
        assertThat(out.get(2).downs()).isEqualTo(2);
        assertThat(out.get(3).downs()).isZero();
    }

    @Test
    void mainBoardStLegacyFivePercentBeforeChangeDate() {
        String sym = "600735.SH";
        LocalDate change = PriceLimits.MAIN_BOARD_ST_LIMIT_CHANGE_DATE;
        List<KlineRow> rows = List.of(
                row(sym, change.minusDays(2), 10.00),
                // ST 历史口径 5%：涨停价 10.50 → 10.50 触板
                row(sym, change.minusDays(1), 10.50),
                // 切换日 2026-07-06 起 10%：昨收 10.50 → 涨停价 11.55 → 10.60 未触板，连板清零
                row(sym, change, 10.60));
        List<LimitStreak> out = LimitStreakCalculator.streaks(rows, List.of(), true);

        assertThat(out.get(1).ups()).isEqualTo(1);
        assertThat(out.get(2).ups()).isZero();
    }

    @Test
    void growthAndBeijingBoardsUseWiderLimits() {
        // 创业板 20%：昨收 10 → 涨停 12.00（11.995 起触板；11.50 不触板）
        List<KlineRow> gem = List.of(
                row("300750.SZ", D0, 10.00), row("300750.SZ", D0.plusDays(1), 11.50),
                row("300750.SZ", D0.plusDays(2), 13.80));
        List<LimitStreak> gemOut = LimitStreakCalculator.streaks(gem, List.of(), false);
        assertThat(gemOut.get(1).ups()).isZero();       // 11.50 < 11.995（主板口径下会触板）
        assertThat(gemOut.get(2).ups()).isEqualTo(1);   // 昨收 11.50 → 涨停 13.80 → 触板

        // 北交所 30%：昨收 10 → 涨停 13.00（12.995 起触板；12.99 不触板）
        List<KlineRow> bj = List.of(
                row("920992.BJ", D0, 10.00), row("920992.BJ", D0.plusDays(1), 12.99),
                row("920992.BJ", D0.plusDays(2), 10.00), row("920992.BJ", D0.plusDays(3), 13.00));
        List<LimitStreak> bjOut = LimitStreakCalculator.streaks(bj, List.of(), false);
        assertThat(bjOut.get(1).ups()).isZero();        // 12.99 < 12.995
        assertThat(bjOut.get(3).ups()).isEqualTo(1);    // 13.00 触板（创业板口径下不会）
    }

    @Test
    void exRightsDayUsesForwardAdjustedPrevCloseAsReference() {
        String sym = "600000.SH";
        LocalDate exDate = D0.plusDays(1);
        // 除权事件 exFactor=2 在 D1（此后无更晚事件 → kToday=1，参考价 = 前复权昨收
        // = 10×0.5 = 5，与交易所除权参考价一致）；前复权口径涨停价 = 5×1.10 = 5.50
        // → 5.495+ 触板
        List<KlineRow> rows = List.of(
                row(sym, D0, 10.00),
                row(sym, exDate, 5.495));
        List<AdjustmentFactor> factors = List.of(new AdjustmentFactor(sym, exDate, 2.0));
        List<LimitStreak> out = LimitStreakCalculator.streaks(rows, factors, false);
        assertThat(out.get(1).ups()).isEqualTo(1);

        // 未触板（5.40 < 5.495）不计数
        List<KlineRow> missRows = List.of(row(sym, D0, 10.00), row(sym, exDate, 5.40));
        assertThat(LimitStreakCalculator.streaks(missRows, factors, false).get(1).ups()).isZero();
    }

    @Test
    void laterExDivEventRestoresExchangeReferencePrice() {
        // 窗口后还有更晚除权事件（TSP 修复的误判场景）：e1=2 在 D1，e2=2 在 D3。
        // k(D0) = 1/4 = 0.25、k(D1) = 1/2 = 0.5 → 复权比跳变，除权参考价
        // = prev_raw × F(prev)/F(today) = 10 × 0.25/0.5 = 5.0（交易所口径）。
        // 旧口径直接取前复权昨收 10×0.25 = 2.5 → 涨停价 2.75 → 平盘 raw 5.0 被误判触板。
        String sym = "600000.SH";
        List<KlineRow> rows = List.of(
                row(sym, D0, 10.00),
                row(sym, D0.plusDays(1), 5.00),   // 除权日平盘：参考价 5.0 → 涨停价 5.5 不触
                row(sym, D0.plusDays(2), 5.20));  // 常态日：参考价 = 昨 raw 5.0 → 涨停 5.5 不触
        List<AdjustmentFactor> factors = List.of(
                new AdjustmentFactor(sym, D0.plusDays(1), 2.0),
                new AdjustmentFactor(sym, D0.plusDays(3), 2.0));
        List<LimitStreak> out = LimitStreakCalculator.streaks(rows, factors, false);
        assertThat(out.get(1).ups()).isZero();   // 旧口径此处误 +1（2.5×1.1=2.75 ≤ 5.0）
        assertThat(out.get(1).downs()).isZero();
        assertThat(out.get(2).ups()).isZero();

        // 触板对照：除权日 raw 5.5 = 参考价 5.0 × 1.1 → 涨停价 5.50 恰触
        List<KlineRow> touch = List.of(row(sym, D0, 10.00), row(sym, D0.plusDays(1), 5.50));
        assertThat(LimitStreakCalculator.streaks(touch, factors, false).get(1).ups()).isEqualTo(1);
    }

    @Test
    void noLimitListingWindowNeverSignalsAndResetsStreak() {
        // 注册制新股上市初期 5 个交易日无涨跌幅：窗口内 +20% 不判触板（计数清零），
        // 窗口外恢复板块口径（创业板 20%）
        String sym = "301001.SZ";
        LocalDate listing = LocalDate.of(2020, 8, 25);
        List<KlineRow> rows = List.of(
                row(sym, listing, 10.00),
                row(sym, listing.plusDays(1), 12.00),       // 窗口内 +20%：不判触板
                row(sym, listing.plusDays(2), 11.00),       // 窗口内回落清零
                row(sym, listing.plusDays(3), 10.50),
                row(sym, listing.plusDays(4), 11.55),       // 窗口内 +10%：不判触板
                row(sym, listing.plusDays(5), 13.86));      // 窗口外（rank 6）：11.55×1.2 恰触
        List<LimitStreak> out = LimitStreakCalculator.streaks(rows, List.of(), false, listing);
        assertThat(out.get(0).ups()).isZero();
        assertThat(out.get(1).ups()).isZero();   // 旧口径（无窗口判定）此处误 +1
        assertThat(out.get(2).ups()).isZero();
        assertThat(out.get(3).ups()).isZero();
        assertThat(out.get(4).ups()).isZero();
        assertThat(out.get(5).ups()).isEqualTo(1);

        // 无上市日（null）→ 窗口不适用：+20% 正常判触板
        List<LimitStreak> noListing = LimitStreakCalculator.streaks(rows, List.of(), false, null);
        assertThat(noListing.get(1).ups()).isEqualTo(1);
        assertThat(noListing.get(5).ups()).isEqualTo(1);
    }

    @Test
    void nonPositivePricesNeverSignal() {
        String sym = "600000.SH";
        List<KlineRow> rows = List.of(
                row(sym, D0, 0),                  // 昨收 0 → 后续不判信号
                row(sym, D0.plusDays(1), 100),
                row(sym, D0.plusDays(2), 105));   // 未触板（涨停 110）
        List<LimitStreak> out = LimitStreakCalculator.streaks(rows, List.of(), false);
        assertThat(out.get(1).ups()).isZero();
        assertThat(out.get(2).ups()).isZero();
    }

    @Test
    void incrementalAppendEqualsFullStreaksOnRandomSeries() {
        Random random = new Random(42L);
        for (int iter = 0; iter < 200; iter++) {
            int len = 1 + random.nextInt(120);
            String sym = random.nextBoolean() ? "600000.SH"
                    : random.nextBoolean() ? "300750.SZ" : "920992.BJ";
            LocalDate date = D0;
            List<KlineRow> rows = new ArrayList<>(len);
            List<AdjustmentFactor> factors = new ArrayList<>();
            boolean riskWarning = random.nextBoolean();
            double prevClose = 10 + random.nextInt(50);
            for (int i = 0; i < len; i++) {
                date = date.plusDays(1 + random.nextInt(3));
                double limitPct = PriceLimits.priceLimitPct(sym, date, riskWarning);
                double close;
                if (i == 0) {
                    close = prevClose;
                } else {
                    double move = (random.nextBoolean() ? 1 : -1) * limitPct
                            * (0.95 + random.nextDouble() * 0.1);   // 围绕触板阈值两侧
                    close = Math.max(0.1, prevClose * (1 + move));
                }
                rows.add(row(sym, date, close));
                if (random.nextInt(30) == 0) {
                    factors.add(new AdjustmentFactor(sym, date, 1 + random.nextDouble()));
                }
                prevClose = close;
            }

            List<LimitStreak> full = LimitStreakCalculator.streaks(rows, factors, riskWarning);

            int split = random.nextInt(len);
            LimitStreakCalculator.State state = LimitStreakCalculator.newState();
            for (int i = 0; i < split; i++) {
                LimitStreakCalculator.append(state, rows.get(i), factors, riskWarning);
            }
            List<LimitStreak> incremental = new ArrayList<>(len - split);
            for (int i = split; i < len; i++) {
                incremental.add(
                        LimitStreakCalculator.append(state, rows.get(i), factors, riskWarning));
            }

            assertThat(incremental)
                    .as("iter %d (len=%d, split=%d, %s, st=%b)", iter, len, split, sym, riskWarning)
                    .containsExactlyElementsOf(full.subList(split, len));
        }
    }

    // ── M53：signalRows 判定价列 + 四信号（TSP compute_limit_signals 列产出镜像） ──

    /** 高/低可定制的行工厂（open 供翘板 close&gt;open 前复权比较）。 */
    private static KlineRow rowOHLC(String symbol, LocalDate date, double open,
                                    double high, double low, double close) {
        return new KlineRow(symbol, date, open, high, low, close, 1000.0, 1e6);
    }

    @Test
    void signalRowsCoverAllFourSeedFlags() {
        String sym = "600000.SH";   // 主板 10%
        List<KlineRow> raw = List.of(
                rowOHLC(sym, D0, 10.00, 10.02, 9.98, 10.00),   // 首行：无昨收 → null 价 + 全 false
                rowOHLC(sym, D0.plusDays(1), 10.05, 11.05, 10.04, 11.00),  // 涨停（收=涨停价 11.00）
                rowOHLC(sym, D0.plusDays(2), 11.10, 12.10, 11.00, 11.50),  // 炸板：high 触 12.10、收 11.50 未及
                rowOHLC(sym, D0.plusDays(3), 10.40, 10.45, 10.35, 10.35),  // 跌停（收=10.35 ≤ 10.35+0.005）
                rowOHLC(sym, D0.plusDays(4), 10.20, 10.40, 10.34, 10.38),  // 翘板：low 触跌停带、收复且收阳
                rowOHLC(sym, D0.plusDays(5), 10.30, 10.42, 10.28, 10.36)); // 常态日：全 false
        List<KlineRow> adjusted = raw;   // 无因子 → 前复权 = raw（close>open 用同一序列）
        List<LimitSignalRow> out = LimitStreakCalculator.signalRows(
                raw, adjusted, List.of(), false, null);

        // 首行：无昨收 → 判定价 null、四信号 false、计数 0
        assertThat(out.get(0).limitUpPrice()).isNull();
        assertThat(out.get(0).limitDownPrice()).isNull();
        assertThat(out.get(0).signalLimitUp()).isFalse();
        assertThat(out.get(0).signalBrokenLimitUp()).isFalse();
        assertThat(out.get(0).consecutiveUps()).isZero();
        // D1 涨停：昨收 10.00 → 生效涨停价 → 判定价 = 生效价 − 0.005 容差
        assertThat(out.get(1).limitUpPrice())
                .isEqualTo(PriceLimits.limitPrice(10.00, 0.10, true) - 0.005);
        assertThat(out.get(1).signalLimitUp()).isTrue();
        assertThat(out.get(1).signalBrokenLimitUp()).isFalse();
        assertThat(out.get(1).consecutiveUps()).isEqualTo(1);
        // D2 炸板：昨收 11.00 → 生效涨停价 → 判定价 −0.005；high ≥ 触、收未及
        double d2LimitUp = PriceLimits.limitPrice(11.00, 0.10, true);
        assertThat(d2LimitUp).isGreaterThan(11.50);        // high 触板、收远未及的形状前提
        assertThat(out.get(2).limitUpPrice()).isEqualTo(d2LimitUp - 0.005);
        assertThat(out.get(2).signalLimitUp()).isFalse();
        assertThat(out.get(2).signalBrokenLimitUp()).isTrue();
        assertThat(out.get(2).consecutiveUps()).isZero();
        // D3 跌停：昨收 11.50 → 生效跌停价 → 判定价 +0.005；收 10.35 ≤ 触发
        double d3LimitDown = PriceLimits.limitPrice(11.50, 0.10, false);
        assertThat(d3LimitDown).isLessThanOrEqualTo(10.35); // 收触跌停带的形状前提
        assertThat(out.get(3).limitDownPrice()).isEqualTo(d3LimitDown + 0.005);
        assertThat(out.get(3).signalLimitDown()).isTrue();
        assertThat(out.get(3).signalLimitDownRecovery()).isFalse();
        // D4 常态回落：昨收 10.35 → 跌停判定价在案但 low 远高于跌停带 → 非翘板
        assertThat(out.get(4).limitDownPrice())
                .isEqualTo(PriceLimits.limitPrice(10.35, 0.10, false) + 0.005);
        assertThat(out.get(4).signalLimitDownRecovery()).isFalse();
        // D5 常态：两价都在、四信号全 false
        assertThat(out.get(5).limitUpPrice()).isNotNull();
        assertThat(out.get(5).signalLimitUp()).isFalse();
        assertThat(out.get(5).signalBrokenLimitUp()).isFalse();
        assertThat(out.get(5).signalLimitDown()).isFalse();
    }

    @Test
    void signalRowsRecoveryRequiresTouchAndPositiveBody() {
        String sym = "600000.SH";
        // D2 造真翘板：昨收 10.00 → 跌停 9.00 → 判定价 9.005；
        // low 8.95 ≤ 9.005 触跌停带、收 9.10 > 9.005 收复、close > open（收阳）
        List<KlineRow> raw = List.of(
                rowOHLC(sym, D0, 9.95, 10.05, 9.90, 10.00),
                rowOHLC(sym, D0.plusDays(1), 9.05, 9.60, 8.95, 9.10));
        List<KlineRow> adjusted = raw;
        List<LimitSignalRow> out = LimitStreakCalculator.signalRows(
                raw, adjusted, List.of(), false, null);
        assertThat(out.get(1).limitDownPrice())
                .isEqualTo(PriceLimits.limitPrice(10.00, 0.10, false) + 0.005);
        assertThat(out.get(1).signalLimitDown()).isFalse();   // 收 9.10 > 9.005 未封死
        assertThat(out.get(1).signalLimitDownRecovery()).isTrue();

        // 同价但收阴（close ≤ open）→ 种子 close > open 不成立 → 非翘板
        List<KlineRow> bearish = List.of(
                raw.get(0),
                rowOHLC(sym, D0.plusDays(1), 9.15, 9.60, 8.95, 9.10));
        List<LimitSignalRow> outBear = LimitStreakCalculator.signalRows(
                bearish, bearish, List.of(), false, null);
        assertThat(outBear.get(1).signalLimitDownRecovery()).isFalse();
    }

    @Test
    void signalRowsNoLimitWindowYieldsNullPricesAndFalseFlags() {
        String sym = "301001.SZ";   // 创业板 20%，2023-02-17 后上市首 5 日无涨跌幅
        List<KlineRow> raw = List.of(
                row(sym, D0, 20.00),
                row(sym, D0.plusDays(1), 24.00),   // dayRank=1 → 窗口内：无判定价
                row(sym, D0.plusDays(2), 22.00));  // dayRank=2 → 窗口内
        List<KlineRow> adjusted = raw;
        List<LimitSignalRow> out = LimitStreakCalculator.signalRows(
                raw, adjusted, List.of(), false, LocalDate.of(2026, 1, 5));
        assertThat(out.get(1).limitUpPrice()).isNull();
        assertThat(out.get(1).limitDownPrice()).isNull();
        assertThat(out.get(1).signalLimitUp()).isFalse();
        assertThat(out.get(1).consecutiveUps()).isZero();
        assertThat(out.get(2).limitUpPrice()).isNull();
        // 第 6 个交易日（dayRank=6）恢复判定价
        List<KlineRow> rawSix = List.of(
                row(sym, D0, 20.00),
                row(sym, D0.plusDays(1), 24.00),
                row(sym, D0.plusDays(2), 22.00),
                row(sym, D0.plusDays(3), 22.5),
                row(sym, D0.plusDays(4), 22.8),
                row(sym, D0.plusDays(5), 23.0),
                row(sym, D0.plusDays(6), 23.2));
        List<LimitSignalRow> outSix = LimitStreakCalculator.signalRows(
                rawSix, rawSix, List.of(), false, LocalDate.of(2026, 1, 5));
        assertThat(outSix.get(6).limitUpPrice()).isNotNull();
    }

    @Test
    void signalRowsRejectMisalignedInput() {
        String sym = "600000.SH";
        List<KlineRow> raw = List.of(row(sym, D0, 10.0));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        LimitStreakCalculator.signalRows(raw, List.of(), List.of(), false, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("aligned");
    }
}
