package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 信号掩码合并口径（TSP strategy.py _build_signal_mask 移植面的单元证据）：
 * signal_/csg_ 前缀列名解析、逐列 OR、缺席列跳过、空清单全 false。
 */
class SignalMaskBuilderTest {

    @Test
    void resolvesPrefixRuleLikeTsp() {
        // 裸名补 signal_ 前缀；signal_/csg_ 开头直用
        assertThat(SignalMaskBuilder.resolveColumnName("ma_golden_cross"))
                .isEqualTo("signal_ma_golden_cross");
        assertThat(SignalMaskBuilder.resolveColumnName("signal_ma_golden_cross"))
                .isEqualTo("signal_ma_golden_cross");
        assertThat(SignalMaskBuilder.resolveColumnName("csg_my_custom"))
                .isEqualTo("csg_my_custom");
    }

    @Test
    void mergesColumnsWithOr() {
        boolean[] a = {true, false, false, true};
        boolean[] b = {false, true, false, true};
        boolean[] merged = SignalMaskBuilder.merge(
                Map.of("signal_a", a, "signal_b", b), List.of("a", "signal_b"), 4);
        assertThat(merged).containsExactly(true, true, false, true);
    }

    @Test
    void missingColumnsAreSkipped() {
        boolean[] a = {true, false};
        boolean[] merged = SignalMaskBuilder.merge(
                Map.of("signal_a", a), List.of("a", "signal_absent", "csg_absent"), 2);
        // 缺席列不报错、不贡献掩码
        assertThat(merged).containsExactly(true, false);
    }

    @Test
    void emptySignalListYieldsAllFalse() {
        boolean[] merged = SignalMaskBuilder.merge(Map.of("signal_a", new boolean[] {true}),
                List.of(), 1);
        assertThat(merged).containsExactly(false);
    }

    @Test
    void noColumnsYieldsAllFalse() {
        boolean[] merged = SignalMaskBuilder.merge(Map.of(), List.of("a"), 3);
        assertThat(merged).containsExactly(false, false, false);
    }

    @Test
    void rejectsLengthMismatch() {
        assertThatThrownBy(() -> SignalMaskBuilder.merge(
                Map.of("signal_a", new boolean[] {true}), List.of("a"), 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("length");
    }
}
