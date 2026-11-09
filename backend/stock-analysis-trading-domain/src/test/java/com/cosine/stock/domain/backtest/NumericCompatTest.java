package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * numpy 数值兼容层单元证据：std（ddof=0，IC 统计面保持）与 stdSample
 * （ddof=1，TSP 引擎/因子分组 Sharpe 口径——样本标准差与主流回测库一致）。
 */
class NumericCompatTest {

    @Test
    void stdIsPopulationStandardDeviation() {
        // [1,2,3,4]: mean 2.5, 平方差和 5 → sqrt(5/4)
        assertThat(NumericCompat.std(new double[] {1, 2, 3, 4}))
                .isCloseTo(Math.sqrt(5.0 / 4), within(1e-12));
        assertThat(NumericCompat.std(new double[0])).isNaN();
    }

    @Test
    void stdSampleIsSampleStandardDeviation() {
        // [1,2,3,4]: sqrt(5/3)（Bessel 修正）；单样本 NaN（调用方守卫落 0）
        assertThat(NumericCompat.stdSample(new double[] {1, 2, 3, 4}))
                .isCloseTo(Math.sqrt(5.0 / 3), within(1e-12));
        assertThat(NumericCompat.stdSample(new double[] {7.5})).isNaN();
        assertThat(NumericCompat.stdSample(new double[0])).isNaN();
    }

    @Test
    void sampleSharpeMatchesTspFormula() {
        // 日收益 pnls → sharpe = mean/stdSample × √252（TSP engine.py L3327 同式）
        double[] pnls = {0.01, -0.005, 0.02, 0.015, -0.002};
        double std = NumericCompat.stdSample(pnls);
        double sharpe = pnls.length > 1 && std > 0
                ? NumericCompat.mean(pnls) / std * Math.sqrt(252.0) : 0.0;
        assertThat(sharpe).isPositive();
        // ddof=1 口径严于 ddof=0（分母更小 → std 更大 → sharpe 更小）
        double stdPop = NumericCompat.std(pnls);
        assertThat(NumericCompat.mean(pnls) / stdPop * Math.sqrt(252.0))
                .isGreaterThan(sharpe);
    }
}
