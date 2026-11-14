package com.cosine.stock.domain.factor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 试算 Rank IC 纯函数单测（票 M4-05）：手算 3 symbol × 4 日小面板的逐日
 * Spearman IC（平均秩、并列取秩），锁定 TSP trial 口径——次报 shift(-1)、
 * 末日次报 null 剔除、IC 序列尾部截取、ddof=0 统计、零方差截面剔除、
 * 全空 message、数值 4/3 位 Python half-even 舍入。
 */
class FactorTrialIcTest {

    static FactorMatrix panel;

    /**
     * close（行 = symbol 段 A/B/C × 4 日）与次报：
     * A: 10, 11, 30, 20 → 次报 0.1, +1.7273, −0.3333, null
     * B: 20, 22.2, 20, 18 → 次报 0.11, −0.0991, −0.1, null
     * C: 30, 28, 10, 12 → 次报 −0.0667, −0.6429, +0.2, null
     */
    @BeforeAll
    static void setUp() {
        List<String> symbols = new ArrayList<>();
        List<LocalDate> dates = new ArrayList<>();
        double[] close = new double[12];
        double[][] bySymbol = {{10, 11, 30, 20}, {20, 22.2, 20, 18}, {30, 28, 10, 12}};
        int i = 0;
        for (String symbol : List.of("A", "B", "C")) {
            for (int d = 0; d < 4; d++) {
                symbols.add(symbol);
                dates.add(LocalDate.of(2026, 1, d + 1));
                close[i++] = bySymbol["ABC".indexOf(symbol)][d];
            }
        }
        panel = FactorMatrix.of(symbols, dates, Map.of("close", close));
    }

    @Test
    void averageRanksHandleTies() {
        double[] ranks = FactorTrialIc.averageRanks(new double[]{1, 1, 3});
        assertThat(ranks[0]).isCloseTo(1.5, within(1e-12));
        assertThat(ranks[1]).isCloseTo(1.5, within(1e-12));
        assertThat(ranks[2]).isCloseTo(3.0, within(1e-12));
    }

    @Test
    void icSeriesMatchesHandComputation() {
        // 因子逐行（A/B/C 段 × d0..d3），逐日截面 A<B<C 或反序：
        // d0 [3,2,1] vs 次报秩 [2,3,1] → IC +0.5
        // d1 [1,2,3] vs 次报秩 [3,2,1] → IC −1.0
        // d2 [2,3,1] vs 次报秩 [1,2,3] → IC −0.5
        // d3 次报 null → 剔除
        double[] factor = {
                3, 1, 2, 9,      // A d0..d3
                2, 2, 3, 9,      // B
                1, 3, 1, 9};     // C
        FactorTrialIc.TrialIcResult result = FactorTrialIc.compute(panel, factor, 40);
        assertThat(result.ok()).isTrue();
        assertThat(result.nDates()).isEqualTo(3);
        assertThat(result.nullRatio()).isCloseTo(0.0, within(1e-12));
        assertThat(result.series()).hasSize(3);
        assertThat(result.series().get(0).ic()).isCloseTo(0.5, within(1e-9));
        assertThat(result.series().get(1).ic()).isCloseTo(-1.0, within(1e-9));
        assertThat(result.series().get(2).ic()).isCloseTo(-0.5, within(1e-9));
        result.series().forEach(p -> assertThat(p.nSymbols()).isEqualTo(3));

        // 统计（ddof=0，对舍入后 IC 序列）: mean −1/3, std 0.62361, ir −0.5345, 胜率 1/3
        assertThat(result.icMean()).isCloseTo(-0.3333, within(1e-4));
        assertThat(result.icStd()).isCloseTo(0.6236, within(1e-4));
        assertThat(result.ir()).isCloseTo(-0.5345, within(1e-3));
        assertThat(result.icWinRate()).isCloseTo(1.0 / 3, within(1e-4));
    }

    @Test
    void tailWindowTruncatesSeries() {
        double[] factor = new double[12];
        for (int i = 0; i < 12; i++) {
            factor[i] = i;   // 逐日截面 3 个互异值
        }
        FactorTrialIc.TrialIcResult result = FactorTrialIc.compute(panel, factor, 2);
        assertThat(result.series()).hasSize(2);   // 取尾部 2 日
        assertThat(result.nDates()).isEqualTo(2);
    }

    @Test
    void allNullFactorReportsMessage() {
        double[] factor = new double[12];
        Arrays.fill(factor, Double.NaN);
        FactorTrialIc.TrialIcResult result = FactorTrialIc.compute(panel, factor, 40);
        assertThat(result.ok()).isTrue();
        assertThat(result.nDates()).isZero();
        assertThat(result.nullRatio()).isCloseTo(1.0, within(1e-12));
        assertThat(result.icMean()).isNull();
        assertThat(result.message()).contains("全为空");
    }

    @Test
    void zeroVarianceCrossSectionReportsMessage() {
        // 因子常数截面 → 秩零方差 → corr null → 无有效 IC 截面
        double[] factor = new double[12];
        Arrays.fill(factor, 1.0);
        FactorTrialIc.TrialIcResult result = FactorTrialIc.compute(panel, factor, 40);
        assertThat(result.nDates()).isZero();
        assertThat(result.message()).contains("无有效 IC 截面");
        assertThat(result.nullRatio()).isCloseTo(0.0, within(1e-12));
    }
}
