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
        // 除权事件 exFactor=2 在 D1：D1 复权比跳变 → 参考价 = 前复权昨收 = 10×0.5 = 5
        // 前复权口径涨停价 = 5×1.10 = 5.50 → 5.495+ 触板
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
