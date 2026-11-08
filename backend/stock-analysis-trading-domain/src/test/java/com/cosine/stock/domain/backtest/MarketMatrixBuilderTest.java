package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 长表面板 → MarketMatrix 构建口径（TSP matrix.py 移植面的单元证据）：
 * 轴编码/float32 收敛/tradable 派生/信号编码/信号右移（停牌缺口不丢信号）。
 */
class MarketMatrixBuilderTest {

    private static final LocalDate D1 = LocalDate.of(2026, 1, 5);
    private static final LocalDate D2 = LocalDate.of(2026, 1, 6);
    private static final LocalDate D3 = LocalDate.of(2026, 1, 7);
    private static final LocalDate D4 = LocalDate.of(2026, 1, 8);

    @Test
    void buildsSortedAxesAndFloat32Storage() {
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("B.SH", D1, 10.37, 10.5, 10.2, 10.45, 1000.0, 3.3, "B", false, false, false, false)
                .addRow("A.SZ", D1, 5.11, 5.2, 5.0, 5.15, 2000.0, 1.7, "A", false, false, true, false)
                .addRow("A.SZ", D2, 5.2, 5.4, 5.1, 5.3, 2200.0, 1.9, "A", false, false, false, false)
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        assertThat(matrix.timeCount()).isEqualTo(2);
        assertThat(matrix.assetCount()).isEqualTo(2);
        // 轴按字典序：A.SZ=0, B.SH=1；日期升序
        assertThat(matrix.symbol(0)).isEqualTo("A.SZ");
        assertThat(matrix.symbol(1)).isEqualTo("B.SH");
        // float32 收敛：10.37 → (double)(float)10.37（≠ 10.37 的 double 表示）
        assertThat(matrix.open(0, 1)).isEqualTo((double) (float) 10.37);
        assertThat(matrix.close(0, 1)).isEqualTo((double) (float) 10.45);
        assertThat(matrix.score(0, 0)).isEqualTo((double) (float) 1.7);
        assertThat(matrix.entry(0, 0)).isTrue();
        assertThat(matrix.name(1)).isEqualTo("B");
    }

    @Test
    void rejectsDuplicateDateSymbolRows() {
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 5.0, 5.1, 4.9, 5.0, 100.0, null, null, false, false, false, false)
                .addRow("A.SZ", D1, 5.0, 5.1, 4.9, 5.0, 100.0, null, null, false, false, false, false)
                .build();
        assertThatThrownBy(() -> MarketMatrixBuilder.build(panel, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unique");
    }

    @Test
    void tradableDerivedFromPriceVolumeValidity() {
        // 停牌日：零量 + 四价同价 → tradable=false；正常日 → true；缺行情 → false
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 10.0, 10.2, 9.8, 10.1, 100.0, null, null, false, false, true, false)
                .addRow("A.SZ", D2, 10.1, 10.1, 10.1, 10.1, 0.0, null, null, false, false, true, false)
                .addRow("A.SZ", D3, 10.1, 10.3, 10.0, 10.2, 100.0, null, null, false, false, true, false)
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        assertThat(matrix.tradable(0, 0)).isTrue();
        assertThat(matrix.tradable(1, 0)).isFalse();
        assertThat(matrix.tradable(2, 0)).isTrue();
    }

    @Test
    void tradableIgnoresNaNPricesLikeNumpyFmaxFmin() {
        // 部分缺失价行（high 缺失）：np.fmax/fmin 忽略 NaN，spread 有限 → 可判停牌；
        // NaN 传播版（Math.max/min）会得 spread=NaN → 误判 tradable=true（审查 S1 回归）
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 10.0, null, 10.0, 10.0, 0.0, null, null, false, false, false, false)
                .addRow("A.SZ", D2, 10.0, null, 9.0, 10.0, 0.0, null, null, false, false, false, false)
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        // D1：有限价全同价（spread=0 ≤ tolerance）+ 零量 → 停牌
        assertThat(matrix.tradable(0, 0)).isFalse();
        // D2：有限价异价（spread=1 > tolerance）→ 非同价停牌形态
        assertThat(matrix.tradable(1, 0)).isTrue();
    }

    @Test
    void signalDelaySkipsMissingBarsAndKeepsSourceTime() {
        // D1 信号 → delay=1 右移到 D3（D2 缺行情行不占位），signal_time 记 D1
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 10.0, 10.2, 9.8, 10.0, 100.0, null, null, false, false, true, false)
                .addRow("A.SZ", D3, 10.0, 10.4, 9.9, 10.3, 100.0, null, null, false, false, false, false)
                .addRow("A.SZ", D4, 10.3, 10.5, 10.1, 10.2, 100.0, null, null, false, false, false, false)
                .build();
        MarketMatrix delayed = MarketMatrixBuilder.build(panel, 1, 1);
        assertThat(delayed.entry(0, 0)).isFalse();
        assertThat(delayed.entry(1, 0)).isTrue();
        assertThat(delayed.entrySignalTime(1, 0)).isEqualTo(0);
        // 右移后的成交口径价 = 目标行 open（open_t+1）
        assertThat(delayed.open(1, 0)).isEqualTo((double) (float) 10.0);
        // delay=0 时信号留在原行
        MarketMatrix plain = MarketMatrixBuilder.build(panel, 0, 0);
        assertThat(plain.entry(0, 0)).isTrue();
        assertThat(plain.entrySignalTime(0, 0)).isEqualTo(0);
    }

    @Test
    void signalCodeIsFirstTrueColumnInIdOrder() {
        boolean[] colBuy = {true, false};
        boolean[] colBuyAlt = {true, false};
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 10.0, 10.2, 9.8, 10.0, 100.0, null, null, false, false, true, false)
                .addRow("A.SZ", D2, 10.0, 10.2, 9.8, 10.0, 100.0, null, null, false, false, false, true)
                .entrySignalColumn("signal_buy", colBuy)
                .entrySignalColumn("signal_buy_alt", colBuyAlt)
                .exitSignalColumn("signal_sell", new boolean[] {false, true})
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        // 首个为 true 的列记码 0（first-true-wins）
        assertThat(matrix.entrySignalCode(0, 0)).isEqualTo(0);
        assertThat(matrix.entrySignalId(0)).isEqualTo("signal_buy");
        assertThat(matrix.exitSignalCode(1, 0)).isEqualTo(0);
        assertThat(matrix.exitSignalId(0)).isEqualTo("signal_sell");
        // 无信号格码为 -1
        assertThat(matrix.entrySignalCode(1, 0)).isEqualTo(-1);
    }

    @Test
    void referencePriceResolvesFirstFinitePositiveColumnInOrder() {
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 10.0, 10.2, 9.8, 10.0, 100.0, null, null, false, false, false, false)
                .referenceColumn("ma5", new double[] {Double.NaN})
                .referenceColumn("ma10", new double[] {19.0})
                .referenceColumn("ma20", new double[] {8.8})
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        // ma10 剔除当根收盘：stripped = (10×19.0 − 10.0)/9 = 20.0（#388 口径）
        assertThat(matrix.referencePrice(0, 0)).isEqualTo(20.0);
    }

    @Test
    void maReferenceColumnsStripCurrentBarClose() {
        // maN 含当根收盘 → 代数剔除：stripped = (window×maN − close)/(window−1)
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 10.0, 10.2, 9.8, 10.0, 100.0, null, null, false, false, false, false)
                .addRow("A.SZ", D2, 20.0, 20.4, 19.6, 20.0, 100.0, null, null, false, false, false, false)
                .referenceColumn("ma5", new double[] {10.0, 14.0})
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        assertThat(matrix.referencePrice(0, 0)).isEqualTo(10.0);   // (5×10 − 10)/4 = 10.0
        assertThat(matrix.referencePrice(1, 0)).isEqualTo(12.5);   // (5×14 − 20)/4 = 12.5
    }

    @Test
    void nonMaReferenceColumnPassesThroughUnstripped() {
        // 非 ma5/ma10/ma20 命名列不剔除当根（上游只对三均线列代数剔除）
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 10.0, 10.2, 9.8, 10.0, 100.0, null, null, false, false, false, false)
                .referenceColumn("vwap_ref", new double[] {9.9})
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        assertThat(matrix.referencePrice(0, 0)).isEqualTo((double) (float) 9.9);
    }

    @Test
    void maStrippedNonPositiveOrNonFiniteIsSkipped() {
        // 剔除后 ≤ 0 / NaN（close 缺失）不注入参考价（TSP use 掩码同条件）
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 10.0, 10.2, 9.8, 10.0, 100.0, null, null, false, false, false, false)
                .addRow("A.SZ", D2, 0.0, 0.0, 0.0, Double.NaN, 100.0, null, null, false, false, false, false)
                .referenceColumn("ma5", new double[] {2.0, 5.0})   // D1 stripped=(10−10)/4=0；D2 close NaN
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        assertThat(matrix.referencePrice(0, 0)).isNaN();
        assertThat(matrix.referencePrice(1, 0)).isNaN();
    }

    @Test
    void lockFlagsCarriedFromPanel() {
        BacktestPanel panel = BacktestPanel.builder()
                .addRow("A.SZ", D1, 11.0, 11.0, 11.0, 11.0, 500.0, null, null, true, false, false, false)
                .addRow("A.SZ", D2, 9.9, 9.9, 9.9, 9.9, 500.0, null, null, false, true, false, false)
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, 0, 0);
        assertThat(matrix.limitUpLocked(0, 0)).isTrue();
        assertThat(matrix.limitUpLocked(1, 0)).isFalse();
        assertThat(matrix.limitDownLocked(1, 0)).isTrue();
    }

    @Test
    void emptyPanelRejected() {
        assertThatThrownBy(() -> MarketMatrixBuilder.build(BacktestPanel.builder().build(), 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
