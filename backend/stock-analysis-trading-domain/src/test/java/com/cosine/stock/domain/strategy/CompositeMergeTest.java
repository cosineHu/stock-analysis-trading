package com.cosine.stock.domain.strategy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * composite 合并器 golden（上游 app/strategy/composite.py 语义直移）：
 * entry 并/交（min_confirm 0=全部 / >0=max(值,1)）、退出来源投影（子 exit 仅在
 * 自身持仓窗口生效 + maxHold 封顶 + symbol 边界截断）、逐日截面排名归一加权
 * 融合分、中性分口径、零权重退化分支（回测=分 0 / 选股=均等）；
 * {@link CompositeStrategy} 校验（1..8 children、去重、weight≥0、禁空 id）与
 * 守护组合 id 幂等派生。
 */
class CompositeMergeTest {

    /** 2 symbol × 4 日 = 8 行；date-major：行 0-1=D1(A,B) 2-3=D2 4-5=D3 6-7=D4。 */
    private static final int ROWS = 8;

    private static Map<String, List<Integer>> symbolRows() {
        // A 偶数行、B 奇数行（date-major 平铺）
        return Map.of("A.SZ", List.of(0, 2, 4, 6), "B.SZ", List.of(1, 3, 5, 7));
    }

    private static List<List<Integer>> dayGroups() {
        return List.of(List.of(0, 1), List.of(2, 3), List.of(4, 5), List.of(6, 7));
    }

    private static boolean[] mask(int... rows) {
        boolean[] m = new boolean[ROWS];
        for (int r : rows) {
            m[r] = true;
        }
        return m;
    }

    private static double[] scores(double... values) {
        if (values.length == ROWS) {
            return values;
        }
        throw new IllegalArgumentException("expect full-row score arrays");
    }

    // ---------------- entry 并/交 ----------------

    @Test
    void unionMergesAnyChildHit() {
        CompositeMerge.MergedSignals merged = CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0), mask(2, 3)), List.of(new boolean[ROWS], new boolean[ROWS]),
                List.of(new double[ROWS], new double[ROWS]), new double[]{0.5, 0.5},
                "union", 1, 250, symbolRows(), dayGroups());
        assertThat(merged.entry()).containsExactly(
                true, false, true, true, false, false, false, false);
    }

    @Test
    void intersectRequiresEffectiveMin() {
        // min_confirm=2 → 仅两子同时命中行（行 2）；min_confirm=0 → 全部子策略都须
        // 确认（effective_min = n_children = 2，与 =2 同形——不是放宽为 OR）
        CompositeMerge.MergedSignals merged = CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0, 2), mask(2, 3)), List.of(new boolean[ROWS], new boolean[ROWS]),
                List.of(new double[ROWS], new double[ROWS]), new double[]{0.5, 0.5},
                "intersect", 2, 250, symbolRows(), dayGroups());
        assertThat(merged.entry()[2]).isTrue();
        assertThat(merged.entry()[0]).isFalse();
        assertThat(merged.entry()[3]).isFalse();
        CompositeMerge.MergedSignals all = CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0, 2), mask(2, 3)), List.of(new boolean[ROWS], new boolean[ROWS]),
                List.of(new double[ROWS], new double[ROWS]), new double[]{0.5, 0.5},
                "intersect", 0, 250, symbolRows(), dayGroups());
        assertThat(all.entry()).containsExactly(
                false, false, true, false, false, false, false, false);
    }

    @Test
    void unknownMergeModeFailsClosed() {
        assertThatThrownBy(() -> CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0)), List.of(new boolean[ROWS]), List.of(new double[ROWS]),
                new double[]{1.0}, "intersects", 1, 250, symbolRows(), dayGroups()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("merge_mode");
    }

    // ---------------- exit 来源投影 ----------------

    @Test
    void exitProjectsToOwnHoldWindowWithSymbolBoundary() {
        // childA：entry 行 0（A@D1）、exit 行 4（A@D3）——maxHold=2 窗口 = 行 0,2，
        // 行 4 在窗外 → 投影掉（「A 的退出信号」不能平掉别的仓位）
        // childB：entry 行 2（A@D2）与行 3（B@D2）、exit 行 4（A@D3）与行 7（B@D4）——
        // A 窗口 = 行 2,4 → 行 4 exit 存活；B 窗口 = 行 3,5 → 行 7 exit 投影掉
        boolean[] exitA = mask(4);
        boolean[] exitB = mask(4, 7);
        CompositeMerge.MergedSignals merged = CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0), mask(2, 3)), List.of(exitA, exitB),
                List.of(new double[ROWS], new double[ROWS]), new double[]{0.5, 0.5},
                "union", 1, 2, symbolRows(), dayGroups());
        assertThat(merged.exit()[4]).isTrue();
        assertThat(merged.exit()[7]).isFalse();
        assertThat(merged.exit()[5]).isFalse();
    }

    @Test
    void holdWindowCapsAtMaxHold() {
        // entry 行 0（A@D1）、maxHold=1 → 窗口仅行 0；exit 行 2 投影掉
        CompositeMerge.MergedSignals merged = CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0), new boolean[ROWS]),
                List.of(mask(2), new boolean[ROWS]),
                List.of(new double[ROWS], new double[ROWS]), new double[]{0.5, 0.5},
                "union", 1, 1, symbolRows(), dayGroups());
        assertThat(merged.exit()[0]).isFalse();   // 行 0 无 exit 信号
        assertThat(merged.exit()[2]).isFalse();   // 行 2 在窗口外
    }

    // ---------------- score 融合 ----------------

    @Test
    void scoreBlendsRankNormalizedAcrossHitChildren() {
        // childA D1 双命中：A=0.9（rank 最优→1.0）、B=0.3（→0.0）
        // childB D1 单命中 A=0.5（单候选→中性 0.5）；权重 0.5/0.5
        // A：(1.0×0.5 + 0.5×0.5)/1.0×100 = 75.0；B：(0.0×0.5)/0.5×100 = 0.0
        double[] scoreA = scores(0.9, 0.3, 0, 0, 0, 0, 0, 0);
        double[] scoreB = scores(0.5, 0, 0, 0, 0, 0, 0, 0);
        CompositeMerge.MergedSignals merged = CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0, 1), mask(0)), List.of(new boolean[ROWS], new boolean[ROWS]),
                List.of(scoreA, scoreB), new double[]{0.5, 0.5},
                "union", 1, 250, symbolRows(), dayGroups());
        assertThat(merged.score()[0]).isEqualTo(75.0);
        assertThat(merged.score()[1]).isEqualTo(0.0);
        assertThat(merged.score()[2]).isEqualTo(0.0);   // merged entry 外恒 0
    }

    @Test
    void zeroTotalWeightsDegenerateToZeroScoreInBacktestPath() {
        // 回测合并零权重退化：safe_sum=1 → 融合分 0（上游 merge_signal_matrices 同款；
        // 选股合并路径的均等退化见 mergeResultsZeroWeightsFallBackToEqual）
        double[] scoreA = scores(0.9, 0, 0, 0, 0, 0, 0, 0);
        double[] scoreB = scores(0.5, 0, 0, 0, 0, 0, 0, 0);
        CompositeMerge.MergedSignals merged = CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0), mask(0)), List.of(new boolean[ROWS], new boolean[ROWS]),
                List.of(scoreA, scoreB), new double[]{0.0, 0.0},
                "union", 1, 250, symbolRows(), dayGroups());
        assertThat(merged.score()[0]).isEqualTo(0.0);
    }

    @Test
    void allZeroScoresStillRankStably() {
        // 双子各单候选命中同一行（score 全 0 的未评分策略物化缺省）：单候选 →
        // 各中性 0.5 → (0.5×0.5 + 0.5×0.5)/1.0×100 = 50.0
        CompositeMerge.MergedSignals merged = CompositeMerge.mergeSignals(
                ROWS, List.of(mask(0), mask(0)), List.of(new boolean[ROWS], new boolean[ROWS]),
                List.of(new double[ROWS], new double[ROWS]), new double[]{0.5, 0.5},
                "union", 1, 250, symbolRows(), dayGroups());
        assertThat(merged.score()[0]).isEqualTo(50.0);
    }

    // ---------------- 选股合并（merge_results 口径） ----------------

    @Test
    void mergeResultsFusesScoresAndAdmitsUniverse() {
        // childA {A:0.9, B:0.3}；childB {A:0.5, C:null(命中无分→中性)}
        // A：rank 归一 childA=1.0、childB=0.5 → (1.0×0.5+0.5×0.5)/1.0×100 = 75.0
        // B：childA rank→0.0 → 0.0；C：中性 0.5 → 50.0
        Map<String, Double> a = new LinkedHashMap<>(Map.of("A.SZ", 0.9, "B.SZ", 0.3));
        Map<String, Double> b = new LinkedHashMap<>();
        b.put("A.SZ", 0.5);
        b.put("C.SZ", null);
        Map<String, Double> fused = CompositeMerge.mergeResults(
                List.of(a, b), new double[]{0.5, 0.5}, "union", 1);
        assertThat(fused.get("A.SZ")).isEqualTo(75.0);
        assertThat(fused.get("B.SZ")).isEqualTo(0.0);
        assertThat(fused.get("C.SZ")).isEqualTo(50.0);
    }

    @Test
    void mergeResultsIntersectFiltersUniverse() {
        Map<String, Double> a = new LinkedHashMap<>(Map.of("A.SZ", 0.9, "B.SZ", 0.3));
        Map<String, Double> b = new LinkedHashMap<>(Map.of("A.SZ", 0.5));
        Map<String, Double> fused = CompositeMerge.mergeResults(
                List.of(a, b), new double[]{0.5, 0.5}, "intersect", 2);
        assertThat(fused).containsOnlyKeys("A.SZ");
        assertThat(fused.get("A.SZ")).isEqualTo(75.0);
    }

    @Test
    void mergeResultsZeroWeightsFallBackToEqual() {
        // 选股合并零权重退化：均等加权（上游 merge_results 同款）。单候选命中 →
        // 双子各中性 0.5 → (0.5 + 0.5)/2×100 = 50.0
        Map<String, Double> a = new LinkedHashMap<>(Map.of("A.SZ", 0.9));
        Map<String, Double> b = new LinkedHashMap<>(Map.of("A.SZ", 0.1));
        Map<String, Double> fused = CompositeMerge.mergeResults(
                List.of(a, b), new double[]{0.0, 0.0}, "union", 1);
        assertThat(fused.get("A.SZ")).isEqualTo(50.0);
    }

    // ---------------- CompositeStrategy ----------------

    @Test
    void guardianComboIdIsOrderInsensitiveAndStable() {
        String left = CompositeStrategy.guardianComboId("sa", "sb");
        String right = CompositeStrategy.guardianComboId("sb", "sa");
        assertThat(left).isEqualTo(right);
        assertThat(left).startsWith("guardian_combo_").hasSize("guardian_combo_".length() + 16);
        assertThat(CompositeStrategy.guardianComboId("sa", "sc"))
                .isNotEqualTo(left);
    }

    @Test
    void guardianComboFactoryBuildsHalfWeightsAndCappedName() {
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                "sa", "sb", "甲策略", "乙策略很长的名字".repeat(10));
        assertThat(combo.children()).hasSize(2);
        assertThat(combo.children().get(0).weight()).isEqualTo(0.5);
        assertThat(combo.children().get(1).weight()).isEqualTo(0.5);
        assertThat(combo.name()).hasSize(60);
        assertThat(combo.effectiveMaxHold()).isEqualTo(CompositeStrategy.DEFAULT_MAX_HOLD);
    }

    @Test
    void compositeValidationFailsClosed() {
        assertThatThrownBy(() -> new CompositeStrategy("c", "n", "",
                List.of(), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompositeStrategy("c", "n", "",
                List.of(new CompositeStrategy.Child("x", -1.0)), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompositeStrategy("c", "n", "",
                List.of(new CompositeStrategy.Child("x", 0.5),
                        new CompositeStrategy.Child("x", 0.5)), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate");
        assertThatThrownBy(() -> new CompositeStrategy("", "n", "",
                List.of(new CompositeStrategy.Child("x", 0.5)), null))
                .isInstanceOf(IllegalArgumentException.class);
        // children 超 8 拒绝
        List<CompositeStrategy.Child> tooMany = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            tooMany.add(new CompositeStrategy.Child("s" + i, 0.1));
        }
        assertThatThrownBy(() -> new CompositeStrategy("c", "n", "", tooMany, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1..8");
    }

    @Test
    void effectiveMaxHoldFollowsUpstreamFallback() {
        assertThat(new CompositeStrategy("c", "n", "",
                List.of(new CompositeStrategy.Child("x", 1.0)), null).effectiveMaxHold())
                .isEqualTo(250);
        assertThat(new CompositeStrategy("c", "n", "",
                List.of(new CompositeStrategy.Child("x", 1.0)), 0).effectiveMaxHold())
                .isEqualTo(250);
        assertThat(new CompositeStrategy("c", "n", "",
                List.of(new CompositeStrategy.Child("x", 1.0)), 3).effectiveMaxHold())
                .isEqualTo(3);
    }

    @Test
    void paramsSchemaDefaultsMatchUpstreamMeta() {
        CompositeStrategy combo = CompositeStrategy.guardianCombo("sa", "sb", "甲", "乙");
        StrategyParams defaults = StrategyParams.defaults(combo.paramsSchema());
        assertThat(defaults.string("merge_mode")).isEqualTo("union");
        assertThat(defaults.integer("min_confirm")).isEqualTo(1);
        // 越界 fail-closed
        assertThatThrownBy(() -> StrategyParams.of(combo.paramsSchema(), Map.of("min_confirm", 99)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
