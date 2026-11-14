package com.cosine.stock.domain.quant;

import java.util.Random;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * EG 两步法协整检验（改进项 10）数学锁定：协整构造序列（y=0.5x+平稳噪声）→
 * 检出协整且 β≈0.5；独立随机游走对 → 不协整；样本不足 → NOT_COMPUTABLE。
 */
class CointegrationTest {

    @Test
    void detectsCointegratedPairWithKnownBeta() {
        Random rng = new Random(42);
        int n = 120;
        double[] logX = new double[n];
        double[] logY = new double[n];
        double x = 0;
        double ar = 0;   // 低自相关 AR 噪声（φ=0.3）——φ 近 1 时 DF 检验功效趋零，
        // 120 样本无法与单位根区分；协整残差语义上就是快速修复的偏离
        for (int i = 0; i < n; i++) {
            // 共同趋势：确定性漂移主导 + 小幅随机游走（单样本 OLS 的 β 估计方差
            // 随游走占比放大，趋势主导才能在单实现下稳定检出）
            x += 0.003 + rng.nextGaussian() * 0.003;
            ar = 0.3 * ar + rng.nextGaussian() * 0.02;
            logX[i] = Math.log(100) + x;
            logY[i] = 0.5 * x + ar + 0.3;
        }
        var r = Cointegration.engleGranger(logY, logX);
        assertThat(r.n()).isEqualTo(n);
        // EG 单样本 OLS 的 β 估计方差可观（样本相关噪声 ~0.1 量级），断言锚定
        // 量级/方向正确而非点精确——点精度是多次重复平均的性质
        assertThat(r.beta()).isCloseTo(0.5, Offset.offset(0.12));
        assertThat(r.coint5Pct()).isTrue();
        assertThat(r.coint1Pct()).isTrue();
        assertThat(r.adfStat()).isLessThan(Cointegration.CRIT_5PCT);
        assertThat(Math.abs(r.spreadZScore())).isLessThanOrEqualTo(4.0);
    }

    @Test
    void independentRandomWalksAreNotCointegrated() {
        Random rng = new Random(20260913);
        int n = 120;
        double[] logA = new double[n], logB = new double[n];
        double a = 0, b = 0;
        for (int i = 0; i < n; i++) {
            a += rng.nextGaussian() * 0.02;
            b += rng.nextGaussian() * 0.02;
            logA[i] = Math.log(50) + a;
            logB[i] = Math.log(80) + b;
        }
        var r = Cointegration.engleGranger(logA, logB);
        // EG 残差检验小样本过拒绝（Phillips 效应）：独立随机游走对在 10%/5% 名义
        // 水平的实际拒绝率远超名义值——断言锚定 1% 水平（固定 seed 下确定性）
        assertThat(r.coint1Pct()).isFalse();
        assertThat(r.n()).isEqualTo(n);
    }

    @Test
    void insufficientSampleIsNotComputable() {
        double[] a = {1, 2, 3, 4, 5};
        var r = Cointegration.engleGranger(a, a.clone());
        assertThat(r).isSameAs(Cointegration.NOT_COMPUTABLE);
        assertThat(Cointegration.engleGranger(null, null)).isSameAs(Cointegration.NOT_COMPUTABLE);
        // 长度不等
        var r2 = Cointegration.engleGranger(new double[31], new double[30]);
        assertThat(r2).isSameAs(Cointegration.NOT_COMPUTABLE);
    }
}
