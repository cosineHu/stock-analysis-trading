package com.cosine.stock.domain.strategy.optimize;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 稳健切分/评分/收敛/高原核（§四十三，上游 robust_optimizer.py 对拍）：K 窗
 * 等分（余数摊前段）、0.6×median+0.4×worst（全坏 -inf）、冠军收敛三档、邻域
 * 高原四档（tol = 5% × max(|冠军|, 极差)）。
 */
class RobustSplitTest {

    @Test
    void splitsWindowsWithRemainderToLeadingSegments() {
        // 100 天（Jan1..Apr10）× 3 段：base=33 rem=1 → 34/33/33
        List<RobustSplit.Window> wins = RobustSplit.splitValidationWindows(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 4, 10), 3);
        assertThat(wins).hasSize(3);
        assertThat(wins.get(0).start()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(wins.get(0).end()).isEqualTo(LocalDate.of(2026, 2, 3));    // 34 天（余数段）
        assertThat(wins.get(1).end()).isEqualTo(LocalDate.of(2026, 3, 8));    // 33 天
        assertThat(wins.get(2).end()).isEqualTo(LocalDate.of(2026, 4, 10));   // 33 天
        // 互不重叠且连续
        assertThat(wins.get(1).start()).isEqualTo(wins.get(0).end().plusDays(1));
        assertThat(wins.get(2).start()).isEqualTo(wins.get(1).end().plusDays(1));
    }

    @Test
    void rejectsKBoundAndShortSpan() {
        assertThatThrownBy(() -> RobustSplit.splitValidationWindows(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31), 1))
                .hasMessageContaining("验证段数");
        assertThatThrownBy(() -> RobustSplit.splitValidationWindows(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31), 3))
                .hasMessageContaining("区间太短");
    }

    @Test
    void robustScoreIsMedianWorstBlendAndHonestOnBadValues() {
        RobustSplit.RobustScore s = RobustSplit.robustScore(List.of(1.0, 5.0, 3.0));
        assertThat(s.median()).isEqualTo(3.0);
        assertThat(s.worst()).isEqualTo(1.0);
        assertThat(s.spread()).isEqualTo(4.0);
        assertThat(s.score()).isEqualTo(0.6 * 3.0 + 0.4 * 1.0);
        // 偶数段中位取均值
        assertThat(RobustSplit.robustScore(List.of(2.0, 4.0)).median()).isEqualTo(3.0);
        // null/NaN/Inf 计入最差但不算有限值（Arrays.asList 容 null）
        RobustSplit.RobustScore bad = RobustSplit.robustScore(
                java.util.Arrays.asList(1.0, null, Double.NaN, Double.NEGATIVE_INFINITY));
        assertThat(bad.worst()).isEqualTo(1.0);
        assertThat(bad.score()).isEqualTo(0.6 * 1.0 + 0.4 * 1.0);
        // 全坏 → score -inf
        assertThat(RobustSplit.robustScore(java.util.Arrays.asList(null, Double.NaN)).score())
                .isEqualTo(Double.NEGATIVE_INFINITY);
    }

    private static Map<String, Object> row(Map<String, Object> params, List<Double> oos) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("params", params);
        r.put("oos_values", oos);
        return r;
    }

    @Test
    void convergenceLabelsUnanimousMajorityScattered() {
        List<Map<String, Object>> rows = List.of(
                row(Map.of("p", 1), List.of(10.0, 1.0)),
                row(Map.of("p", 2), List.of(5.0, 8.0)),
                row(Map.of("p", 3), List.of(1.0, 9.0)));
        // 段冠军 p1 / p2 → max_count=1, k=2 → majority（>k/2=1.0 需 >1，1 不大于 1
        // → scattered）
        Map<String, Object> out = RobustSplit.championConvergence(rows, 2, "max", "sortino",
                r -> (Map<String, Object>) r.get("params"),
                r -> (List<Double>) r.get("oos_values"),
                r -> false);
        assertThat(out.get("label")).isEqualTo("scattered");
        assertThat(out.get("max_count")).isEqualTo(1);
        // 全段同冠 → unanimous
        List<Map<String, Object>> same = List.of(
                row(Map.of("p", 1), List.of(10.0, 10.0)),
                row(Map.of("p", 2), List.of(1.0, 1.0)));
        Map<String, Object> uni = RobustSplit.championConvergence(same, 2, "max", "sortino",
                r -> (Map<String, Object>) r.get("params"),
                r -> (List<Double>) r.get("oos_values"),
                r -> false);
        assertThat(uni.get("label")).isEqualTo("unanimous");
    }

    @Test
    void plateauLabelsByDecayRatio() {
        // 网格 p ∈ [1..5]，冠军 3；邻居 2/4 得分接近冠军 → plateau
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (long p = 1; p <= 5; p++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("params", Map.of("p", p));
            r.put("score", p == 3 ? 2.0 : p == 2 || p == 4 ? 1.98 : 0.5);
            r.put("disqualified", false);
            rows.add(r);
        }
        Map<String, Object> out = RobustSplit.neighborhoodPlateau(rows, Map.of("p", 3L), 2.0,
                r -> (Double) r.get("score"), r -> false, 0.05);
        // 极差 = 2.0-0.5 = 1.5 > |冠军| 2.0? 否 → scale=2.0, tol=0.1；衰减 0.02 ≤ 0.1
        assertThat(out.get("label")).isEqualTo("plateau");
        assertThat((double) out.get("ratio")).isEqualTo(1.0);
        // 邻居大幅衰减 → peak
        List<Map<String, Object>> peakRows = new java.util.ArrayList<>();
        for (long p = 1; p <= 5; p++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("params", Map.of("p", p));
            r.put("score", p == 3 ? 2.0 : 0.0);
            r.put("disqualified", false);
            peakRows.add(r);
        }
        Map<String, Object> peak = RobustSplit.neighborhoodPlateau(peakRows, Map.of("p", 3L), 2.0,
                r -> (Double) r.get("score"), r -> false, 0.05);
        assertThat(peak.get("label")).isEqualTo("peak");
        // 邻域全缺 → isolated
        Map<String, Object> isolated = RobustSplit.neighborhoodPlateau(
                List.of(row(Map.of("p", 3), null)), Map.of("p", 3), 2.0,
                r -> null, r -> false, 0.05);
        assertThat(isolated.get("label")).isEqualTo("isolated");
    }
}
