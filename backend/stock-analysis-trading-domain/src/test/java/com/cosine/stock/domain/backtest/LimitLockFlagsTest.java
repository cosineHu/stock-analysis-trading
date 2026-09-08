package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 涨跌停锁标志现算口径（TSP matrix.py _limit_lock_matrices 移植面的单元证据）：
 * 整数分半进位涨跌停价 + 0.005 触板容差 + 主板 ST 历史口径 + 板块幅度 + 停牌缺口推进。
 */
class LimitLockFlagsTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);
    private static final LocalDate D2 = LocalDate.of(2025, 6, 3);

    @Test
    void limitUpTouchWithinHalfCentTolerance() {
        // prev=14.17 → 涨停价 15.59（整数分半进位）；15.585 ≈ 15.59 - 0.005 触板
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ"), List.of(D1, D2), new double[] {14.17, 15.585},
                List.of("甲", "甲"));
        assertThat(flags.limitUp()[0]).isFalse(); // 首行无参考价
        assertThat(flags.limitUp()[1]).isTrue();
        assertThat(flags.limitDown()[1]).isFalse();
    }

    @Test
    void onePriceScenarioReproducesFixtureRounding() {
        // fixture 场景同款：一字涨停价 = 整数分半进位 prev×1.10（15.59），收盘恰在涨停价
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("SIM02.SZ", "SIM02.SZ"), List.of(D1, D2), new double[] {14.17, 15.59},
                List.of("模拟02", "模拟02"));
        assertThat(flags.limitUp()[1]).isTrue();
        // 非主板 20%：prev=100 → 涨停价 120.0
        LimitLockFlags growth = LimitLockFlags.compute(
                List.of("300001.SZ", "300001.SZ"), List.of(D1, D2), new double[] {100.0, 120.0},
                List.of("创", "创"));
        assertThat(growth.limitUp()[1]).isTrue();
        // 北交所 30%：prev=10 → 跌停价 7.0
        LimitLockFlags bj = LimitLockFlags.compute(
                List.of("920001.BJ", "920001.BJ"), List.of(D1, D2), new double[] {10.0, 7.0},
                List.of("北", "北"));
        assertThat(bj.limitDown()[1]).isTrue();
        assertThat(bj.limitUp()[1]).isFalse();
    }

    @Test
    void mainBoardStLegacyFivePercentBeforeChangeDate() {
        // ST 名称 + 主板 + 2026-07-06 前 → 5%：prev=10.00 → 涨停价 10.50（恰触板）
        LimitLockFlags before = LimitLockFlags.compute(
                List.of("000001.SZ", "000001.SZ"),
                List.of(LocalDate.of(2026, 7, 3), LocalDate.of(2026, 7, 4)),
                new double[] {10.0, 10.5}, List.of("ST甲", "ST甲"));
        assertThat(before.limitUp()[1]).isTrue();
        // 变更日后（含 2026-07-06 当日）ST 与非 ST 同 10%：10.5 不再触板
        LimitLockFlags after = LimitLockFlags.compute(
                List.of("000001.SZ", "000001.SZ"),
                List.of(LocalDate.of(2026, 7, 3), LocalDate.of(2026, 7, 6)),
                new double[] {10.0, 10.5}, List.of("ST甲", "ST甲"));
        assertThat(after.limitUp()[1]).isFalse();
        // 非 ST 名称同日恒 10%
        LimitLockFlags nonSt = LimitLockFlags.compute(
                List.of("000001.SZ", "000001.SZ"),
                List.of(LocalDate.of(2026, 7, 3), LocalDate.of(2026, 7, 4)),
                new double[] {10.0, 10.5}, List.of("甲", "甲"));
        assertThat(nonSt.limitUp()[1]).isFalse();
    }

    @Test
    void suspensionGapAdvancesReferenceAcrossMissingDays() {
        // D2 停牌缺席 → D3 的参考价是 D1 收盘（TSP previous_raw 仅在 present 格推进）
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ"),
                List.of(D1, D2.plusDays(1)),
                new double[] {10.0, 11.0},
                List.of("甲", "甲"));
        assertThat(flags.limitUp()[1]).isTrue(); // 11.0 = 10.0×1.1
    }

    @Test
    void nearLimitWithoutTouchStaysFalse() {
        // 9% 涨幅不触板（涨停价 11.0，收盘 10.9 > 11.0 - 0.005 不成立）
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ"), List.of(D1, D2), new double[] {10.0, 10.9},
                List.of("甲", "甲"));
        assertThat(flags.limitUp()[1]).isFalse();
        assertThat(flags.limitDown()[1]).isFalse();
    }

    @Test
    void invalidPricesProduceNoSignal() {
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ", "A.SZ"), List.of(D1, D2, D2.plusDays(1)),
                new double[] {10.0, Double.NaN, 0.0}, List.of("甲", "甲", "甲"));
        assertThat(flags.limitUp()[1]).isFalse();
        assertThat(flags.limitDown()[1]).isFalse();
        assertThat(flags.limitUp()[2]).isFalse();
    }

    @Test
    void rowOrderIsIrrelevant() {
        // 乱序输入与日期升序输入同结果（组内按 date 排序推进）
        LimitLockFlags shuffled = LimitLockFlags.compute(
                List.of("A.SZ", "B.SZ", "A.SZ", "B.SZ"),
                List.of(D2, D1, D1, D2),
                new double[] {11.0, 5.0, 10.0, 4.5},
                List.of("甲", "乙", "甲", "乙"));
        assertThat(shuffled.limitUp()[0]).isTrue();   // A.SZ D2 行（行 0）：10→11 = +10% 触涨停
        assertThat(shuffled.limitDown()[3]).isTrue(); // B.SZ D2 行（行 3）：5→4.5 = -10% 触跌停
    }

    @Test
    void rejectsMisalignedInputs() {
        assertThatThrownBy(() -> LimitLockFlags.compute(
                List.of("A.SZ"), List.of(D1, D2), new double[] {10.0, 11.0}, List.of("甲")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("row-aligned");
    }
}
