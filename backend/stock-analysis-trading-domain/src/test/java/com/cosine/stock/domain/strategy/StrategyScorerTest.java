package com.cosine.stock.domain.strategy;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 截面评分器对拍（checkpoint §二十九；上游 build_matrix_score 运行面逐条语义，
 * 向量手工按公式 {@code score = 100 × Σ[归一 × w/Σw]} 复算）：
 * 权重清洗、截面 min-max 归一、不变化行 0.5、directions=low 翻转、
 * 非有限 fail-closed 零分、effective_scoring 合并/替换、directions 过滤、
 * 三受控虚拟因子的窗口滚动语义（含 min_samples fail-closed）。
 */
class StrategyScorerTest {

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            row.put((String) pairs[i], pairs[i + 1]);
        }
        return row;
    }

    // ------------------------------------------------------------ scoreRows

    @Test
    void weightedNormalizationMatchesFormula() {
        // close: A=10 B=20（截面 [0,1]）；rsi: A=60 B=20（翻转后 A=1 B=0）
        // 权重 {close:3, rsi:1} → A = 100×(0×0.75 + 1×0.25) = 25；B = 100×(1×0.75 + 0) = 75
        List<Map<String, Object>> rows = List.of(
                row("symbol", "A", "close", 10.0, "rsi_14", 60.0),
                row("symbol", "B", "close", 20.0, "rsi_14", 20.0));
        double[] scores = StrategyScorer.scoreRows(rows,
                Map.of("close", 3.0, "rsi_14", 1.0), Map.of());
        assertThat(scores[0]).isCloseTo(25.0, within(1e-9));
        assertThat(scores[1]).isCloseTo(75.0, within(1e-9));
    }

    @Test
    void directionLowFlipsNormalization() {
        // 单字段 {close:1}，directions=low → 归一翻转：低值得满分
        List<Map<String, Object>> rows = List.of(
                row("symbol", "A", "close", 10.0),
                row("symbol", "B", "close", 20.0));
        double[] scores = StrategyScorer.scoreRows(rows,
                Map.of("close", 1.0), Map.of("close", "low"));
        assertThat(scores[0]).isCloseTo(100.0, within(1e-9));
        assertThat(scores[1]).isCloseTo(0.0, within(1e-9));
        // 方向仅作用于声名字段：未声名字段保持 high
        double[] mixed = StrategyScorer.scoreRows(rows,
                Map.of("close", 1.0), Map.of("rsi_14", "low"));
        assertThat(mixed[0]).isCloseTo(0.0, within(1e-9));
    }

    @Test
    void nonVaryingCrossSectionContributesHalf() {
        // 两行 close 相同 → 不变化截面 → 0.5；与变化字段 amount 混权：
        // A = 100×(0.5×(1/3) + 0×(2/3)) = 16.66…；B = 100×(0.5×(1/3) + 1×(2/3)) = 83.33…
        List<Map<String, Object>> rows = List.of(
                row("symbol", "A", "close", 15.0, "amount", 100.0),
                row("symbol", "B", "close", 15.0, "amount", 200.0));
        double[] scores = StrategyScorer.scoreRows(rows,
                new LinkedHashMap<>(Map.of("close", 1.0, "amount", 2.0)), Map.of());
        assertThat(scores[0]).isCloseTo(100.0 / 6, within(1e-9));
        assertThat(scores[1]).isCloseTo(500.0 / 6, within(1e-9));
    }

    @Test
    void nonFiniteFieldZeroesRowFailClosed() {
        // A 的 amount 缺档（null）→ all_finite 不成立 → 整行零分（不补零不臆造）；
        // B：close 截面 [0,1] 贡献 0.5，amount 仅一有限值 → 不变化截面 0.5 贡献 0.25
        // → 75（min/max 只统计有限值）
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("symbol", "A", "close", 10.0, "amount", null));
        rows.add(row("symbol", "B", "close", 20.0, "amount", 300.0));
        double[] scores = StrategyScorer.scoreRows(rows,
                Map.of("close", 1.0, "amount", 1.0), Map.of());
        assertThat(scores[0]).isCloseTo(0.0, within(1e-9));
        assertThat(scores[1]).isCloseTo(75.0, within(1e-9));
        // 单候选：截面不变化 → 0.5/字段 → 满权重 50 分
        double[] single = StrategyScorer.scoreRows(
                List.of(row("symbol", "A", "close", 10.0)), Map.of("close", 1.0), Map.of());
        assertThat(single[0]).isCloseTo(50.0, within(1e-9));
        // 缺列（键整体不在行上）同非有限语义
        double[] missingColumn = StrategyScorer.scoreRows(
                List.of(row("symbol", "A", "close", 10.0)),
                Map.of("close", 1.0, "up_days_20d", 1.0), Map.of());
        assertThat(missingColumn[0]).isCloseTo(0.0, within(1e-9));
    }

    @Test
    void zeroWeightsDroppedAndEmptyScoringYieldsZeros() {
        List<Map<String, Object>> rows = List.of(
                row("symbol", "A", "close", 10.0, "rsi_14", 60.0),
                row("symbol", "B", "close", 20.0, "rsi_14", 20.0));
        // close 权重 0 → 不参与；rsi_14 全权：A=100、B=0
        double[] zeroDropped = StrategyScorer.scoreRows(rows,
                Map.of("close", 0.0, "rsi_14", 2.0), Map.of());
        assertThat(zeroDropped[0]).isCloseTo(100.0, within(1e-9));
        assertThat(zeroDropped[1]).isCloseTo(0.0, within(1e-9));
        // 全零权重 / 空表 → 全零分（调用方不接线的守护路径）
        double[] allZero = StrategyScorer.scoreRows(rows, Map.of("close", 0.0), Map.of());
        assertThat(allZero).containsExactly(0.0, 0.0);
        assertThat(StrategyScorer.scoreRows(rows, Map.of(), Map.of())).containsExactly(0.0, 0.0);
    }

    // ------------------------------------------------- effectiveScoring / directions

    @Test
    void effectiveScoringMergeAndReplace() {
        Map<String, Double> defaults = Map.of("momentum_20d", 0.4, "vol_ratio_5d", 0.3);
        // 局部合并：默认 + 覆盖同键覆写
        Map<String, Double> merged = StrategyScorer.effectiveScoring(defaults,
                Map.of("scoring", Map.of("vol_ratio_5d", 0.6, "change_pct", 0.1)));
        assertThat(merged).containsEntry("momentum_20d", 0.4)
                .containsEntry("vol_ratio_5d", 0.6)
                .containsEntry("change_pct", 0.1);
        // scoring_replace=true → 整体替换（默认不残留）
        Map<String, Double> replaced = StrategyScorer.effectiveScoring(defaults,
                Map.of("scoring", Map.of("change_pct", 1.0), "scoring_replace", true));
        assertThat(replaced).containsExactlyEntriesOf(Map.of("change_pct", 1.0));
        // replace 且覆盖非映射 → 空表（上游同语义）；非数值权重键跳过
        // （垃圾不毒化），非替换路径默认权重保留
        assertThat(StrategyScorer.effectiveScoring(defaults,
                Map.of("scoring", "oops", "scoring_replace", true))).isEmpty();
        Map<String, Double> garbage = StrategyScorer.effectiveScoring(defaults,
                Map.of("scoring", Map.of("change_pct", "not-a-number", "rsi_14", 1)));
        assertThat(garbage).containsEntry("momentum_20d", 0.4)
                .containsEntry("vol_ratio_5d", 0.3)
                .containsEntry("rsi_14", 1.0)
                .doesNotContainKey("change_pct");
    }

    @Test
    void scoringDirectionsFilteredToHighLow() {
        Map<String, String> dirs = StrategyScorer.scoringDirections(Map.of(
                "scoring_directions", Map.of("momentum_20d", "low", "vol_ratio_5d", "high",
                        "change_pct", "down")));
        assertThat(dirs).containsOnlyKeys("momentum_20d", "vol_ratio_5d")
                .containsEntry("momentum_20d", "low").containsEntry("vol_ratio_5d", "high");
        assertThat(StrategyScorer.scoringDirections(Map.of())).isEmpty();
        assertThat(StrategyScorer.scoringDirections(
                Map.of("scoring_directions", "oops"))).isEmpty();
    }

    // ------------------------------------------------------------ 虚拟因子

    @Test
    void upDays20dRollingSumFailClosed() {
        // 21 根连续上涨 bar → 20 个上涨日
        List<StrategyBar> rising = TestBars.closes("A", LocalDate.of(2026, 1, 1),
                10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
                21, 22, 23, 24, 25, 26, 27, 28, 29, 30);
        assertThat(StrategyScorer.virtualValue("up_days_20d",
                TestBars.window("A", rising))).isEqualTo(20.0);
        // 20 根 bar（仅 19 个变动）→ min_samples=20 fail-closed null
        List<StrategyBar> short19 = rising.subList(0, 20);
        assertThat(StrategyScorer.virtualValue("up_days_20d",
                TestBars.window("A", short19))).isNull();
        // 21 根、其中一日回落 → 19
        List<StrategyBar> oneDown = new ArrayList<>(TestBars.closes("A",
                LocalDate.of(2026, 1, 1),
                10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
                21, 22, 23, 24, 25, 26, 27, 28, 26, 30));
        assertThat(StrategyScorer.virtualValue("up_days_20d",
                TestBars.window("A", oneDown))).isEqualTo(19.0);
    }

    @Test
    void limitUpCount60dRollingSumFailClosed() {
        // 60 根 bar、恰 3 根连板（consecutive_limit_ups>0）→ 3
        List<StrategyBar> bars = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            bars.add(TestBars.bar("A", LocalDate.of(2026, 1, 1).plusDays(i))
                    .consec(i >= 57 ? 1 : 0, 0).build());
        }
        assertThat(StrategyScorer.virtualValue("limit_up_count_60d",
                TestBars.window("A", bars))).isEqualTo(3.0);
        // 59 根 → min_samples=60 fail-closed null
        assertThat(StrategyScorer.virtualValue("limit_up_count_60d",
                TestBars.window("A", bars.subList(0, 59)))).isNull();
    }

    @Test
    void turnoverRatio5dRelativeStrengthFailClosed() {
        // 前 5 日换手 2.0、今日 3.0 → 3/2 − 1 = 0.5
        List<StrategyBar> bars = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            bars.add(TestBars.bar("A", LocalDate.of(2026, 1, 1).plusDays(i))
                    .turnoverRate(i == 5 ? 3.0 : 2.0).build());
        }
        assertThat(StrategyScorer.virtualValue("turnover_ratio_5d",
                TestBars.window("A", bars))).isCloseTo(0.5, within(1e-9));
        // 今日缺观测 → null；仅 5 根 bar → null；基均零 → null（分母守卫）
        bars.set(5, TestBars.bar("A", LocalDate.of(2026, 1, 6)).turnoverRate(null).build());
        assertThat(StrategyScorer.virtualValue("turnover_ratio_5d",
                TestBars.window("A", bars))).isNull();
        assertThat(StrategyScorer.virtualValue("turnover_ratio_5d",
                TestBars.window("A", bars.subList(0, 5)))).isNull();
        List<StrategyBar> zeroBase = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            zeroBase.add(TestBars.bar("A", LocalDate.of(2026, 1, 1).plusDays(i))
                    .turnoverRate(i == 5 ? 1.0 : 0.0).build());
        }
        assertThat(StrategyScorer.virtualValue("turnover_ratio_5d",
                TestBars.window("A", zeroBase))).isNull();
    }

    @Test
    void virtualFieldsScoreEndToEnd() {
        // active_limit_gene 评分域 {limit_up_count_60d, momentum_20d, turnover_ratio_5d}
        // 手工装饰虚拟因子后走 scoreRows：A 连板多/动量强 → 高分；B 全中性 → 低分
        Map<String, Object> a = row("symbol", "A", "momentum_20d", 0.2,
                "limit_up_count_60d", 10.0, "turnover_ratio_5d", 0.5);
        Map<String, Object> b = row("symbol", "B", "momentum_20d", 0.0,
                "limit_up_count_60d", 0.0, "turnover_ratio_5d", 0.0);
        Map<String, Double> scoring = Map.of("limit_up_count_60d", 0.4,
                "momentum_20d", 0.3, "turnover_ratio_5d", 0.3);
        double[] scores = StrategyScorer.scoreRows(List.of(a, b), scoring, Map.of());
        // A：0.4×1 + 0.3×1 + 0.3×1 = 1 → 100；B 反向 → 0
        assertThat(scores[0]).isCloseTo(100.0, within(1e-9));
        assertThat(scores[1]).isCloseTo(0.0, within(1e-9));
    }

    @Test
    void unknownVirtualFieldIsNull() {
        assertThat(StrategyScorer.virtualValue("not_a_factor",
                TestBars.window("A", List.of()))).isNull();
        assertThat(StrategyScorer.virtualValue("signal_limit_up",
                TestBars.window("A", List.of()))).isNull();
    }

    // ------------------------------------------------------------ scoringValue（回测面板取值面）

    @Test
    void scoringValueResolvesBarDerivedAndVirtualDomains() {
        // 趋势族经 TrendBasicIndicators：trend(ma5, ma10, ma20, ma60, volRatio5d, changePct)
        // → volRatio=2.0、changePct=5.0；衍生族经 DerivedIndicators（本 fixture 未产出）
        StrategyBar bar = TestBars.bar("A", LocalDate.of(2026, 1, 1))
                .trend(10.5, null, 10.0, null, 2.0, 5.0)
                .build();
        StrategyWindow window = TestBars.window("A", List.of(bar));
        assertThat(StrategyScorer.scoringValue("change_pct", window)).isEqualTo(5.0);
        assertThat(StrategyScorer.scoringValue("vol_ratio_5d", window)).isEqualTo(2.0);
        assertThat(StrategyScorer.scoringValue("ma20", window)).isEqualTo(10.0);
        // derived 未产出 → null（fail-closed，不臆造）
        assertThat(StrategyScorer.scoringValue("momentum_20d", window)).isNull();
        assertThat(StrategyScorer.scoringValue("amplitude", window)).isNull();
        // 受控虚拟域路由 + 未知域
        assertThat(StrategyScorer.scoringValue("turnover_ratio_5d", window)).isNull();
        assertThat(StrategyScorer.scoringValue("not_a_field", window)).isNull();
    }
}
