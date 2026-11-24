package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M129：{@link OverviewWindowCalculator} 与两个族级计算器的<b>对拍</b>。
 *
 * <p>精简计算器存在的唯一理由是性能，但性能不能换来口径漂移——本测试用随机
 * 行情（含未披露 volume、停牌缺口、< 60 行的短序列）逐行比对
 * {@code high60d/low60d}（对 {@link DerivedIndicatorCalculator}）与
 * {@code volRatio5d}（对 {@link TrendBasicIndicatorCalculator}）：
 * 任一列不等即失败。这样「精简实现」的正确性不依赖人读公式，而依赖全量实现的
 * 独立产出。
 */
class OverviewWindowCalculatorTest {

    @Test
    void matchesFullFamilies() {
        Random random = new Random(20261124L);
        for (int series = 0; series < 60; series++) {
            int length = 5 + random.nextInt(130);
            List<KlineRow> rows = randomSeries(random, "60000" + series + ".SH", length);

            OverviewWindowCalculator.State fast = OverviewWindowCalculator.newState();
            DerivedIndicatorCalculator.State derived = DerivedIndicatorCalculator.newState();
            TrendBasicIndicatorState trend = TrendBasicIndicatorCalculator.newState();
            for (int i = 0; i < rows.size(); i++) {
                KlineRow bar = rows.get(i);
                OverviewWindowCalculator.Stats stats = OverviewWindowCalculator.append(fast, bar);
                DerivedIndicators full = DerivedIndicatorCalculator.append(derived, bar);
                TrendBasicIndicators basic = TrendBasicIndicatorCalculator.append(trend, bar);

                assertThat(stats.high60d())
                        .as("series %d row %d high60d", series, i)
                        .isEqualTo(full.high60d());
                assertThat(stats.low60d())
                        .as("series %d row %d low60d", series, i)
                        .isEqualTo(full.low60d());
                assertThat(stats.volRatio5d())
                        .as("series %d row %d volRatio5d", series, i)
                        .isEqualTo(basic.volRatio5d());
            }
        }
    }

    @Test
    void insufficientWindowYieldsNulls() {
        // 全量有量的 59 行序列：收盘窗不足 60 → 极值 null；量窗已足 5 → 量比非 null
        List<KlineRow> rows = new ArrayList<>();
        LocalDate day = LocalDate.of(2026, 1, 1);
        for (int i = 0; i < 59; i++) {
            rows.add(new KlineRow("600001.SH", day.plusDays(i), 10, 10.2, 9.8, 10 + i * 0.01,
                    1000.0, 10_000.0));
        }
        OverviewWindowCalculator.State state = OverviewWindowCalculator.newState();
        OverviewWindowCalculator.Stats last = null;
        for (KlineRow row : rows) {
            last = OverviewWindowCalculator.append(state, row);
        }
        assertThat(last).isNotNull();
        assertThat(last.high60d()).isNull();
        assertThat(last.low60d()).isNull();
        assertThat(last.volRatio5d()).isEqualTo(1.0);
    }

    @Test
    void undisclosedVolumeBreaksRatioWindow() {
        // 第 3 行（下标 2）volume=null：其后的量比窗口在它滑出 5 行窗之前一律 null。
        // 量窗在 append 里「先取分母、后 push」→ 行 i 的分母 = 行 i-5..i-1。
        //   行 5：分母含下标 0..4（含 null）→ null
        //   行 6：分母含下标 1..5（含 null）→ null
        //   行 7：分母含下标 2..6（含 null）→ null
        //   行 8：分母含下标 3..7（无 null）→ 非 null
        List<KlineRow> rows = new ArrayList<>();
        LocalDate day = LocalDate.of(2026, 1, 1);
        for (int i = 0; i < 9; i++) {
            rows.add(new KlineRow("600001.SH", day.plusDays(i), 10, 10.2, 9.8, 10,
                    i == 2 ? null : 1000.0, 10_000.0));
        }
        OverviewWindowCalculator.State state = OverviewWindowCalculator.newState();
        List<Double> ratios = new ArrayList<>();
        for (KlineRow row : rows) {
            ratios.add(OverviewWindowCalculator.append(state, row).volRatio5d());
        }
        for (int i = 0; i <= 7; i++) {
            assertThat(ratios.get(i)).as("row %d", i).isNull();
        }
        assertThat(ratios.get(8)).isEqualTo(1.0);
    }

    private List<KlineRow> randomSeries(Random random, String symbol, int length) {
        List<KlineRow> rows = new ArrayList<>(length);
        LocalDate day = LocalDate.of(2026, 1, 1);
        double close = 10.0;
        for (int i = 0; i < length; i++) {
            // 缺口：随机跳过若干自然日（模拟停牌缺口，指标按有效观测推进）
            day = day.plusDays(1 + random.nextInt(3));
            close = Math.max(0.5, close * (1 + (random.nextDouble() - 0.5) * 0.2));
            Double volume = random.nextInt(12) == 0 ? null : 500.0 + random.nextInt(3000);
            rows.add(new KlineRow(symbol, day, close * 0.99, close * 1.02,
                    close * 0.98, close, volume, volume == null ? null : volume * close));
        }
        return rows;
    }
}
