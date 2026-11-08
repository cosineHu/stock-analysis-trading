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

    // ── 除权双序列（票 03：TSP matrix.py L2185-2210 移植面） ─────────── */

    @Test
    void adjustmentJumpSwitchesReferenceToAdjustedPrevClose() {
        // 除权日场景（10 送 10 后真实价格跳半，前复权序列连续）：
        //   D1: raw=10.00, close=5.00（历史已按除权因子 0.5 折半，复权比 0.5）
        //   D2: raw=5.20, close=5.20（除权日真实价 5.2，因子归 1 → 复权比跳变 1.0）
        //     → 参考价切「前复权昨收」= 5.00；跌停价 4.50；raw 5.20 不触跌停。
        //     （若仍取未复权昨收 10.00 → 跌停价 9.00 → 5.20 虚假触跌停锁——正是要防的误挂）
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ"),
                List.of(D1, D2),
                new double[] {5.00, 5.20},
                new double[] {10.00, 5.20},
                List.of("甲", "甲"));
        assertThat(flags.limitDown()[1]).isFalse();
        assertThat(flags.limitUp()[1]).isFalse();
    }

    @Test
    void referenceRevertsToRawPrevCloseAfterJumpDay() {
        // 跳变日后（复权比恒定）：参考价回落「未复权昨收」口径——
        //   D2: raw=5.20；D3: raw=4.60（真实 -11.5%）
        //     → 参考价 = D2 raw 5.20 → 跌停价 4.68 → 4.60 ≤ 4.685 触跌停；
        //     （若仍按前复权昨收 5.00 之外误用更早参考 → 4.50 → 不触——两种口径可区分）
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ", "A.SZ"),
                List.of(D1, D2, D2.plusDays(1)),
                new double[] {5.00, 5.20, 4.60},
                new double[] {10.00, 5.20, 4.60},
                List.of("甲", "甲", "甲"));
        assertThat(flags.limitDown()[2]).isTrue();
        // 涨停侧镜像：参考价 = D2 raw 5.20 → 涨停价 5.72（恰触）
        LimitLockFlags up = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ", "A.SZ"),
                List.of(D1, D2, D2.plusDays(1)),
                new double[] {5.00, 5.20, 5.72},
                new double[] {10.00, 5.20, 5.72},
                List.of("甲", "甲", "甲"));
        assertThat(up.limitUp()[2]).isTrue();
    }

    @Test
    void tinyAdjustmentRatioDriftDoesNotSwitchReference() {
        // 复权比微漂（|Δ| ≤ 1e-6）不触发参考价切换（TSP 阈值语义）：
        //   D1: raw=10.0, close=5.0（比 0.5）；D2: raw=10.95（真实 +9.5%）,
        //   close=10.95×0.5000005（比 0.5+5e-7，微漂）
        //   → 参考价仍取未复权昨收 10.0 → 涨停价 11.0 → 10.95 不触
        //   （若误切参考价 5.0/0.5 → 涨停价 5.5 → 10.95 触——两口径可区分）
        LimitLockFlags drift = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ"),
                List.of(D1, D2),
                new double[] {5.0, 10.95 * 0.5000005},
                new double[] {10.0, 10.95},
                List.of("甲", "甲"));
        assertThat(drift.limitUp()[1]).isFalse();
        // 对照：跳变口径（>1e-6）→ 参考价 = 前复权昨收 ÷ 当日复权比
        //   = 5.0/0.51 = 9.8039 → 涨停价 10.78 → 10.95 ≥ 10.775 触涨停
        //   （除权日真实 +9.5% 按交易所参考价正确判触——修复「真触板漏检」）
        LimitLockFlags jump = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ"),
                List.of(D1, D2),
                new double[] {5.0, 10.95 * 0.51},
                new double[] {10.0, 10.95},
                List.of("甲", "甲"));
        assertThat(jump.limitUp()[1]).isTrue();
    }

    @Test
    void dualSequenceEqualsSingleSequenceWhenNoAdjustment() {
        // 无除权输入（close == raw_close，复权比恒 1）→ 双序列与单序列口径逐格等价
        //（fixture 全场景无除权 → 票02 golden 结果不变）
        double[] closes = {14.17, 15.585, 14.10, Double.NaN, 11.0};
        List<String> symbols = List.of("A.SZ", "A.SZ", "A.SZ", "A.SZ", "A.SZ");
        List<LocalDate> dates = List.of(D1, D2, D2.plusDays(1), D2.plusDays(2), D2.plusDays(3));
        List<String> names = List.of("甲", "甲", "甲", "甲", "甲");
        LimitLockFlags single = LimitLockFlags.compute(symbols, dates, closes, names);
        LimitLockFlags dual = LimitLockFlags.compute(symbols, dates, closes, closes.clone(), names);
        assertThat(dual.limitUp()).isEqualTo(single.limitUp());
        assertThat(dual.limitDown()).isEqualTo(single.limitDown());
        assertThat(dual.limitUp()[1]).isTrue(); // 14.17 → 15.585 涨停触板（既有锚定场景）
    }

    @Test
    void invalidRawRowDoesNotAdvanceAndProducesNoSignal() {
        // raw 非有限/0 的行：无信号且不推进 previous_*（保守口径，不污染次日参考）
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ", "A.SZ"),
                List.of(D1, D2, D2.plusDays(1)),
                new double[] {10.0, Double.NaN, 11.0},
                new double[] {10.0, 0.0, 11.0},
                List.of("甲", "甲", "甲"));
        assertThat(flags.limitDown()[1]).isFalse();
        // NaN 行不占位 → D3 参考 = D1 未复权昨收 10.0（复权比恒 1 无跳变）
        // → 涨停价 11.0 恰触
        assertThat(flags.limitUp()[2]).isTrue();
    }

    @Test
    void laterAdjustmentJumpRestoresExchangeReferencePrice() {
        // 窗口后还有更晚除权事件（TSP 修复的误判场景）：两次复权比跳变。
        //   D1: raw=10.0, close=2.5（比 0.25）；D2: raw=5.0, close=2.5（比 0.5 跳变）
        //     → 参考价 = 2.5/0.5 = 5.0（交易所除权参考价）→ 平盘 raw 5.0 不触板。
        //     旧口径直接取前复权昨收 2.5 → 涨停价 2.75 → raw 5.0 被误判涨停锁死。
        //   D3: raw=2.75, close=2.75（比 1.0 跳变）→ 参考价 = 2.5/1.0 = 2.5
        //     → 涨停价 2.75 恰触（正对照）。
        LimitLockFlags flags = LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ", "A.SZ"),
                List.of(D1, D2, D2.plusDays(1)),
                new double[] {2.5, 2.5, 2.75},
                new double[] {10.0, 5.0, 2.75},
                List.of("甲", "甲", "甲"));
        assertThat(flags.limitUp()[1]).isFalse();   // 旧口径此处误 true（虚假涨停锁）
        assertThat(flags.limitDown()[1]).isFalse();
        assertThat(flags.limitUp()[2]).isTrue();
    }

    @Test
    void gemPreRegistrationAnd302PrefixUseRetroLimits() {
        // 创业板 2020-08-24 前回溯 10%：prev=10 → 涨停价 11.0 恰触
        //（旧口径 20% → 涨停价 12.0 → 11.0 不触）
        LimitLockFlags pre = LimitLockFlags.compute(
                List.of("300001.SZ", "300001.SZ"),
                List.of(LocalDate.of(2020, 8, 21), LocalDate.of(2020, 8, 24).minusDays(1)),
                new double[] {10.0, 11.0}, List.of("创", "创"));
        assertThat(pre.limitUp()[1]).isTrue();
        // 改革日后 20%：prev=10 → 涨停价 12.0 恰触
        LimitLockFlags post = LimitLockFlags.compute(
                List.of("300001.SZ", "300001.SZ"),
                List.of(LocalDate.of(2020, 8, 21), LocalDate.of(2020, 8, 25)),
                new double[] {10.0, 12.0}, List.of("创", "创"));
        assertThat(post.limitUp()[1]).isTrue();
        // 302 前缀 = 创业板 20%（旧口径落主板 10%）
        LimitLockFlags gem302 = LimitLockFlags.compute(
                List.of("302001.SZ", "302001.SZ"),
                List.of(D1, D2),
                new double[] {100.0, 120.0}, List.of("创", "创"));
        assertThat(gem302.limitUp()[1]).isTrue();
    }

    @Test
    void dualSequenceRejectsMisalignedRaws() {
        assertThatThrownBy(() -> LimitLockFlags.compute(
                List.of("A.SZ", "A.SZ"), List.of(D1, D2),
                new double[] {10.0, 11.0}, new double[] {10.0}, List.of("甲", "甲")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("row-aligned");
    }
}
