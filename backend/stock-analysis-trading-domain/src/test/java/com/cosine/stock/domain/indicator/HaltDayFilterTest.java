package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 停牌日过滤（TSP pipeline.filter_halt_days 镜像，票 M2-02）：
 * open=high=0（无集合竞价），或 volume=amount=0（零成交兼容判据）→ 停牌行，
 * 计算指标前剔除（否则污染 MA/量比）；volume/amount 为 null=未披露 ≠ 0，不过滤。
 */
class HaltDayFilterTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);

    private static KlineRow row(double open, double high, double close, Double volume, Double amount) {
        return new KlineRow("600000.SH", D0, open, high, close * 0.9, close, volume, amount);
    }

    @Test
    void openHighBothZeroIsHaltedEvenWithForwardFilledClose() {
        // 停牌日 close 可能被数据源填为昨收价（TSP 注释口径），仍按停牌剔除
        assertThat(HaltDayFilter.isHalted(row(0, 0, 10.0, 0.0, 0.0))).isTrue();
        assertThat(HaltDayFilter.isHalted(row(0, 0, 10.0, 500.0, 5e6))).isTrue();
    }

    @Test
    void zeroVolumeAndZeroAmountIsHalted() {
        assertThat(HaltDayFilter.isHalted(row(9.9, 10.0, 10.0, 0.0, 0.0))).isTrue();
    }

    @Test
    void normalRowAndPartiallyZeroRowSurvive() {
        assertThat(HaltDayFilter.isHalted(row(9.9, 10.0, 10.0, 500.0, 5e6))).isFalse();
        // 仅 volume=0 但 amount>0（数据源异常但非停牌判据）不过滤
        assertThat(HaltDayFilter.isHalted(row(9.9, 10.0, 10.0, 0.0, 5e6))).isFalse();
    }

    @Test
    void nullVolumeOrAmountMeansUndisclosedNotHalted() {
        assertThat(HaltDayFilter.isHalted(row(9.9, 10.0, 10.0, null, null))).isFalse();
        assertThat(HaltDayFilter.isHalted(row(9.9, 10.0, 10.0, null, 5e6))).isFalse();
    }

    @Test
    void filterRemovesOnlyHaltedRowsPreservingOrder() {
        List<KlineRow> rows = List.of(
                row(9.9, 10.0, 10.0, 100.0, 1e6),
                row(0, 0, 10.0, 0.0, 0.0),
                row(10.0, 10.2, 10.1, 200.0, 2e6));
        List<KlineRow> out = HaltDayFilter.filter(rows);
        assertThat(out).hasSize(2);
        assertThat(out.get(0).volume()).isEqualTo(100.0);
        assertThat(out.get(1).volume()).isEqualTo(200.0);
    }
}
