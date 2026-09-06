package com.cosine.stock.domain.market.adjustment;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 票14 TDD：双源事件并集 + 来源标记（AC1）、fuyao 主基准（AC2）、
 * 差异阈值边界（AC3，恰好 0.1% 不告警、超过才告警、阈值内静默可查）。
 */
class AdjustmentMergerTest {

    static final LocalDate D1 = LocalDate.of(2026, 6, 10);
    static final LocalDate D2 = LocalDate.of(2026, 7, 1);

    static AdjustmentEvent fuyao(String sym, LocalDate d, Double factor) {
        return new AdjustmentEvent(sym, d, AdjustmentSource.FUYAO, 0.05, 0.3, null, null, factor);
    }

    static AdjustmentEvent tick(String sym, LocalDate d, Double factor) {
        return new AdjustmentEvent(sym, d, AdjustmentSource.TICKFLOW, 0, 0, null, null, factor);
    }

    @Test
    void unionWithSourceMarking() {
        // fuyao: (A,D1)(A,D2)；tickflow: (A,D1)(B,D1) → 并集 3 事件：
        // (A,D1)=BOTH（fuyao 成分保留），(A,D2)=FUYAO，(B,D1)=TICKFLOW
        var r = AdjustmentMerger.merge(
                List.of(fuyao("000001.SZ", D1, 1.3071895424836601), fuyao("000001.SZ", D2, 1.02)),
                List.of(tick("000001.SZ", D1, 1.3072), tick("600519.SH", D1, 1.5)),
                10);
        assertThat(r.mergedEvents()).hasSize(3);
        assertThat(r.mergedEvents()).extracting(AdjustmentEvent::source)
                .containsExactly(AdjustmentSource.BOTH, AdjustmentSource.FUYAO, AdjustmentSource.TICKFLOW);
        // BOTH 事件保留 fuyao 成分（dividend 0.05 / bonus 0.3，含配股公式口径）
        AdjustmentEvent both = r.mergedEvents().get(0);
        assertThat(both.symbol()).isEqualTo("000001.SZ");
        assertThat(both.exDate()).isEqualTo(D1);
        assertThat(both.dividendPerShare()).isEqualTo(0.05);
        assertThat(both.perShareBonus()).isEqualTo(0.3);
        assertThat(both.exFactor()).isEqualTo(1.3071895424836601);
    }

    @Test
    void discrepancyExactlyAtThresholdIsWithin() {
        // 恰好 10 bps（0.1%）：f=2.0, t=2.002 → diff = 0.002/2×10000 = 10 bps → 不告警
        var r = AdjustmentMerger.merge(
                List.of(fuyao("000001.SZ", D1, 2.0)),
                List.of(tick("000001.SZ", D1, 2.002)),
                10);
        assertThat(r.exceeded()).isEmpty();
        assertThat(r.withinThreshold()).hasSize(1);
        assertThat(r.withinThreshold().get(0).diffBps()).isCloseTo(10.0, within(1e-9));
        assertThat(r.withinThreshold().get(0).exceeds()).isFalse();
        // 阈值内差异静默记录但可查来源（两源因子均可查）
        assertThat(r.withinThreshold().get(0).fuyaoFactor()).isEqualTo(2.0);
        assertThat(r.withinThreshold().get(0).tickflowFactor()).isEqualTo(2.002);
    }

    @Test
    void discrepancyAboveThresholdAlerts() {
        // 20 bps > 10 bps → 告警
        var r = AdjustmentMerger.merge(
                List.of(fuyao("000001.SZ", D1, 2.0)),
                List.of(tick("000001.SZ", D1, 2.004)),
                10);
        assertThat(r.exceeded()).hasSize(1);
        assertThat(r.exceeded().get(0).diffBps()).isCloseTo(20.0, within(1e-9));
        assertThat(r.exceeded().get(0).exceeds()).isTrue();
        assertThat(r.withinThreshold()).isEmpty();
    }

    @Test
    void identicalFactorsNoDiscrepancy() {
        var r = AdjustmentMerger.merge(
                List.of(fuyao("000001.SZ", D1, 1.3071895424836601)),
                List.of(tick("000001.SZ", D1, 1.3071895424836601)),
                10);
        assertThat(r.mergedEvents()).hasSize(1);
        assertThat(r.exceeded()).isEmpty();
        assertThat(r.withinThreshold()).isEmpty();
    }

    @Test
    void missingFactorOnEitherSideNotCompared() {
        // fuyao 因子未推导（null）或 tickflow 无因子 → 只并集不比较
        var r = AdjustmentMerger.merge(
                List.of(fuyao("000001.SZ", D1, null)),
                List.of(tick("000001.SZ", D1, 1.3)),
                10);
        assertThat(r.mergedEvents()).hasSize(1);
        assertThat(r.exceeded()).isEmpty();
        assertThat(r.withinThreshold()).isEmpty();
    }

    @Test
    void customThresholdChangesClassification() {
        // 同样 20 bps 差异：阈值 25 → 静默；阈值 15 → 告警（阈值可配，AC4 域层语义）
        var silent = AdjustmentMerger.merge(
                List.of(fuyao("000001.SZ", D1, 2.0)), List.of(tick("000001.SZ", D1, 2.004)), 25);
        assertThat(silent.exceeded()).isEmpty();
        var alert = AdjustmentMerger.merge(
                List.of(fuyao("000001.SZ", D1, 2.0)), List.of(tick("000001.SZ", D1, 2.004)), 15);
        assertThat(alert.exceeded()).hasSize(1);
    }
}
