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
}
