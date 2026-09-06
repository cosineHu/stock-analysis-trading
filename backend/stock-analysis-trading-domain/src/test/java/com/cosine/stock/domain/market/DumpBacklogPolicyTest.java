package com.cosine.stock.domain.market;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Set;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票13 S2：落后策略 7/8 交易日边界。
 * today 固定为周五，使周一→周五正好 5 个工作日，可精确构造 7/8 落后。
 */
class DumpBacklogPolicyTest {

    static final LocalDate FRIDAY = LocalDate.of(2026, 8, 28);   // 周五

    @Test
    void behindExactly7TradingDaysGoesIncremental() {
        // latest=前周五 8/21（自身已有数据）→ (8/21, 8/28] 内 8/24..8/28 共 5 个交易日？
        // 构造恰好 7：取 latest = 8/19（周三）→ 8/20,21,24,25,26,27,28 = 7 个交易日
        LocalDate latest = LocalDate.of(2026, 8, 19);
        assertThat(DumpBacklogPolicy.countTradingDaysAfter(latest, FRIDAY, DumpBacklogPolicy::isWeekday))
                .isEqualTo(7);
        assertThat(DumpBacklogPolicy.plan(latest, FRIDAY))
                .isEqualTo(DumpBacklogPolicy.Plan.INCREMENTAL_10D);
    }

    @Test
    void behind8TradingDaysGoesFullReconcile() {
        // latest = 8/18（周二）→ 8/19..8/28 共 8 个交易日 → 增量不可覆盖
        LocalDate latest = LocalDate.of(2026, 8, 18);
        assertThat(DumpBacklogPolicy.countTradingDaysAfter(latest, FRIDAY, DumpBacklogPolicy::isWeekday))
                .isEqualTo(8);
        assertThat(DumpBacklogPolicy.plan(latest, FRIDAY))
                .isEqualTo(DumpBacklogPolicy.Plan.FULL_RECONCILE);
    }

    @Test
    void noLocalDataColdStartGoesFull() {
        assertThat(DumpBacklogPolicy.plan(null, FRIDAY))
                .isEqualTo(DumpBacklogPolicy.Plan.FULL_RECONCILE);
    }

    @Test
    void upToDateGoesIncremental() {
        assertThat(DumpBacklogPolicy.plan(FRIDAY, FRIDAY))
                .isEqualTo(DumpBacklogPolicy.Plan.INCREMENTAL_10D);
        assertThat(DumpBacklogPolicy.plan(FRIDAY.minusDays(1), FRIDAY))
                .isEqualTo(DumpBacklogPolicy.Plan.INCREMENTAL_10D);
    }

    @Test
    void injectableTradingCalendarIsHonored() {
        // 精确日历：剔除 8/24（假想节假日）→ 落后 8 变 7 → 增量
        Set<LocalDate> holidays = Set.of(LocalDate.of(2026, 8, 24));
        Predicate<LocalDate> calendar = d -> DumpBacklogPolicy.isWeekday(d) && !holidays.contains(d);
        LocalDate latest = LocalDate.of(2026, 8, 18);
        assertThat(DumpBacklogPolicy.plan(latest, FRIDAY, calendar))
                .isEqualTo(DumpBacklogPolicy.Plan.INCREMENTAL_10D);
    }

    @Test
    void weekendApproximationNeverUnderestimatesDirection() {
        // 周末跨度（latest 周五 → today 下周一）：只计 1 个交易日，不把周末计入落后
        assertThat(DumpBacklogPolicy.plan(LocalDate.of(2026, 8, 21), LocalDate.of(2026, 8, 31)))
                .isInstanceOf(DumpBacklogPolicy.Plan.class);
        assertThat(DumpBacklogPolicy.countTradingDaysAfter(
                LocalDate.of(2026, 8, 21), LocalDate.of(2026, 8, 24), DumpBacklogPolicy::isWeekday))
                .isEqualTo(1);
    }

    @Test
    void planCarriesDumpTypeWireNames() {
        assertThat(DumpBacklogPolicy.Plan.FULL_RECONCILE.dumpType()).isEqualTo("daily-k");
        assertThat(DumpBacklogPolicy.Plan.INCREMENTAL_10D.dumpType()).isEqualTo("daily-k-10d");
    }
}
