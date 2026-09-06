package com.cosine.stock.domain.market.adjustment;

import com.cosine.stock.domain.market.KlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 票14 TDD：交易所除权公式（§12.11，含配股）、half-up 舍入、
 * 前复权约定（除权日不除自身因子）与 dump 口径对拍（AC5）。
 */
class ForwardAdjustmentCalculatorTest {

    static final LocalDate EX = LocalDate.of(2026, 6, 10);

    @Test
    void referencePriceCashDividendPlusBonus() {
        // P=10, 10送3 (S=0.3), 每股分红 0.05：ref = (10−0.05)/1.3 = 7.6538… → half-up 7.65
        Double ref = ForwardAdjustmentCalculator.referencePrice(10.0, 0.05, 0.3, null, null);
        assertThat(ref).isEqualTo(7.65);
    }

    @Test
    void referencePriceHalfUpNotBankersRounding() {
        // (10−0.05)/1.3 = 7.6538 已验证；再取一个第 3 位为 5 的边界：
        // P=10, D=0.1, S=0: 9.9 → 9.90；构造 x.xx5 精确边界：P=10, D=0.155, S=0 → 9.845 → 9.85（half-up）
        assertThat(ForwardAdjustmentCalculator.referencePrice(10.0, 0.155, 0.0, null, null))
                .isEqualTo(9.85);
    }

    @Test
    void referencePriceWithAllotment() {
        // P=10, 配股 AR=0.2 @ AP=5, 无分红：ref = (10 + 0.2×5)/1.2 = 9.1667 → 9.17
        assertThat(ForwardAdjustmentCalculator.referencePrice(10.0, 0.0, 0.0, 0.2, 5.0))
                .isEqualTo(9.17);
    }

    @Test
    void eventFactorIsPrevCloseOverReferencePrice() {
        // factor = 10/7.65 ≈ 1.3071895（TSP ex_factor：单事件 pre/post 比值）
        AdjustmentEvent event = new AdjustmentEvent("600519.SH", EX, AdjustmentSource.FUYAO,
                0.05, 0.3, null, null, null);
        Double factor = ForwardAdjustmentCalculator.eventFactor(10.0, event);
        assertThat(factor).isCloseTo(10.0 / 7.65, within(1e-12));
    }

    @Test
    void eventFactorNullWhenComponentsInvalid() {
        // 分母 ≤ 0 或前收盘 ≤ 0：不可推导 → null（禁止造数）
        assertThat(ForwardAdjustmentCalculator.referencePrice(10.0, 0.0, -1.5, null, null)).isNull();
        assertThat(ForwardAdjustmentCalculator.referencePrice(0.0, 0.0, 0.0, null, null)).isNull();
        AdjustmentEvent event = new AdjustmentEvent("600519.SH", EX, AdjustmentSource.FUYAO,
                0.0, -1.5, null, null, null);
        assertThat(ForwardAdjustmentCalculator.eventFactor(10.0, event)).isNull();
    }

    @Test
    void forwardFactorDividesOnlyStrictlyLaterEvents() {
        // 约定对拍 TSP pipeline._apply_adj_factor：adjusted = raw / ∏(exDate > date 的因子)
        List<AdjustmentFactor> factors = List.of(
                new AdjustmentFactor("600519.SH", LocalDate.of(2025, 1, 5), 2.0),
                new AdjustmentFactor("600519.SH", EX, 1.3),
                new AdjustmentFactor("600519.SH", LocalDate.of(2026, 9, 1), 1.1));
        // 除权日当天：自身因子不参与（仅其后 9-01 事件）→ 乘数 1/1.1（而非 1/(1.3×1.1)）
        assertThat(ForwardAdjustmentCalculator.forwardFactor(factors, EX))
                .isCloseTo(1.0 / 1.1, within(1e-12));
        // 2025-01-05 当天：其后两个事件 → 乘数 1/(1.3×1.1)
        assertThat(ForwardAdjustmentCalculator.forwardFactor(factors, LocalDate.of(2025, 1, 5)))
                .isCloseTo(1.0 / (1.3 * 1.1), within(1e-12));
        // 两事件之间 → 1/1.1
        assertThat(ForwardAdjustmentCalculator.forwardFactor(factors, LocalDate.of(2026, 6, 11)))
                .isCloseTo(1.0 / 1.1, within(1e-12));
    }

    @Test
    void forwardAdjustedPrevCloseEqualsExchangeReferencePrice() {
        // AC5（dump 口径对拍）：除权前收盘 × 前复权乘数 == 交易所除权参考价。
        // fuyao forward 序列在除权日把前收盘复权为参考价（7.65），即
        // adjusted(prevClose) = P / factor = P / (P/ref) = ref。
        AdjustmentEvent event = new AdjustmentEvent("600519.SH", EX, AdjustmentSource.FUYAO,
                0.05, 0.3, null, null, null);
        double factor = ForwardAdjustmentCalculator.eventFactor(10.0, event);
        List<AdjustmentFactor> factors = List.of(new AdjustmentFactor("600519.SH", EX, factor));
        List<KlineRow> adjusted = ForwardAdjustmentCalculator.forwardAdjust(
                List.of(new KlineRow("600519.SH", EX.minusDays(1), 10.2, 10.5, 9.9, 10.0, 1.0, 1.0)),
                factors);
        assertThat(adjusted.get(0).close()).isEqualTo(7.65);
        // 除权日之后的行不调整（最新价与未复权一致）
        List<KlineRow> after = ForwardAdjustmentCalculator.forwardAdjust(
                List.of(new KlineRow("600519.SH", EX, 7.6, 7.8, 7.5, 7.7, 1.0, 1.0)),
                factors);
        assertThat(after.get(0).close()).isEqualTo(7.7);
    }
}
