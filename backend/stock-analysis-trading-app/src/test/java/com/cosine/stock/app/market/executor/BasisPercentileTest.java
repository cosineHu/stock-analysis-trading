package com.cosine.stock.app.market.executor;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M83 基差历史分位纯函数锁（wangwang「T4/T10 分别只与同期限历史比较」口径近似）：
 * 分位方向（0=最贴水/100=最升水）、样本不足如实缺窗、含当前值入池。
 */
final class BasisPercentileTest {

    @Test
    void rankDirectionAndPctRange() {
        // 近 4 期：-90,-85,-88,-87；当前 -85.57 → 池 5 值，比它小的 3 个 → rank4/pct75
        Map<String, Object> out = FuturesViewExe.basisPercentile(
                -85.57, List.of(-90.0, -85.0, -88.0, -87.0), new int[]{4});
        assertThat(out).containsKey("t4");
        @SuppressWarnings("unchecked")
        Map<String, Object> t4 = (Map<String, Object>) out.get("t4");
        assertThat(t4.get("samples")).isEqualTo(5);
        assertThat(t4.get("rank")).isEqualTo(4);
        assertThat((double) t4.get("pct")).isEqualTo(75.0);
    }

    @Test
    void deepestDiscountGetsZero() {
        Map<String, Object> out = FuturesViewExe.basisPercentile(
                -95.0, List.of(-90.0, -85.0, -88.0, -87.0), new int[]{4});
        @SuppressWarnings("unchecked")
        Map<String, Object> t4 = (Map<String, Object>) out.get("t4");
        assertThat(t4.get("rank")).isEqualTo(1);
        assertThat((double) t4.get("pct")).isEqualTo(0.0);
    }

    @Test
    void insufficientWindowOmitted() {
        Map<String, Object> out = FuturesViewExe.basisPercentile(
                -85.0, List.of(-90.0, -85.0), new int[]{4, 10});
        assertThat(out).as("两窗样本均不足 → 全缺（调用方回落缓存/前端不渲染）").isNull();
    }

    @Test
    void t10UsesOnlyLastTen() {
        List<Double> hist = new java.util.ArrayList<>();
        for (int i = 0; i < 15; i++) {
            hist.add(-100.0 + i);   // -100..-86
        }
        Map<String, Object> out = FuturesViewExe.basisPercentile(-90.0, hist, new int[]{10});
        assertThat(out).containsKey("t10");
        @SuppressWarnings("unchecked")
        Map<String, Object> t10 = (Map<String, Object>) out.get("t10");
        // hist=-100..-86；末 10 期 = -95..-86；当前 -90 → 池 11 值，比它小的 5 个
        // （-95,-94,-93,-92,-91）→ rank 6
        assertThat(t10.get("rank")).isEqualTo(6);
        assertThat(t10.get("samples")).isEqualTo(11);
    }
}
