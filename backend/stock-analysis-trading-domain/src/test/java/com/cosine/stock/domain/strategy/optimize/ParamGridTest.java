package com.cosine.stock.domain.strategy.optimize;

import java.util.List;
import java.util.Map;

import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParamType;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 参数网格核（§四十三，上游 optimizer.py 数学段对拍）：spec 三型展开（整数计数
 * 保端点/向下取整防越界）、schema 闭区间 fail-closed、笛卡尔积字典序、组合数
 * 上限 2000、目标值归一（缺/坏值 -inf、min 取负）与方向推导。
 */
class ParamGridTest {

    private static final List<StrategyParam> SCHEMA = List.of(
            StrategyParam.intParam("window", "窗口", 20, 5, 60),
            StrategyParam.floatParam("ratio", "比例", 0.5, 0.1, 0.9, 0.1),
            StrategyParam.string("mode", "模式", "a"));

    @Test
    void rangeExpandsIntegerCountedCandidatesIncludingEndpoints() {
        // 0.1~0.9 步长 0.1：浮点累加会丢端点，整数计数 + 1e-9 容差保住 0.9
        List<Object> cands = ParamGrid.candidatesFor("ratio",
                new ParamGrid.GridSpec.Range(0.1, 0.9, 0.1), SCHEMA.get(1));
        assertThat(cands).hasSize(9);
        assertThat((double) cands.get(0)).isEqualTo(0.1);
        assertThat((double) cands.get(8)).isEqualTo(0.9);
    }

    @Test
    void rangeTruncatesRatherThanOvershootingMax() {
        // 5~19 步长 7 → n=2（5,12,19），四舍五入会造 26 越界候选——向下取整防
        List<Object> cands = ParamGrid.candidatesFor("window",
                new ParamGrid.GridSpec.Range(5.0, 19.0, 7.0), SCHEMA.get(0));
        assertThat(cands).containsExactly(5L, 12L, 19L);
    }

    @Test
    void candidatesFailClosedOutsideSchemaBounds() {
        assertThatThrownBy(() -> ParamGrid.candidatesFor("window",
                new ParamGrid.GridSpec.Values(List.of(3L)), SCHEMA.get(0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超出范围");
        assertThatThrownBy(() -> ParamGrid.candidatesFor("window",
                new ParamGrid.GridSpec.Range(-1.0, 10.0, 2.0), SCHEMA.get(0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unknownParamAndEmptyGridRejected() {
        assertThatThrownBy(() -> ParamGrid.gridCandidates(SCHEMA,
                Map.of("nope", new ParamGrid.GridSpec.Values(List.of(1L)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不存在");
        assertThatThrownBy(() -> ParamGrid.gridCandidates(SCHEMA, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("参数网格为空");
    }

    @Test
    void expandProducesCartesianDictionaryOrder() {
        // LinkedHashMap 保序——expandParamGrid 字典序 = 输入键序（Map.of 不保序）
        Map<String, ParamGrid.GridSpec> ordered = new java.util.LinkedHashMap<>();
        ordered.put("window", new ParamGrid.GridSpec.Values(List.of(10L, 20L)));
        ordered.put("mode", new ParamGrid.GridSpec.Values(List.of("a", "b")));
        List<Map<String, Object>> combos = ParamGrid.expandParamGrid(SCHEMA, ordered);
        assertThat(combos).hasSize(4);
        // 首参数最外层（字典序）——plateau 候选序依赖
        assertThat(combos.get(0)).containsEntry("window", 10L).containsEntry("mode", "a");
        assertThat(combos.get(1)).containsEntry("window", 10L).containsEntry("mode", "b");
        assertThat(combos.get(2)).containsEntry("window", 20L).containsEntry("mode", "a");
        assertThat(combos.get(3)).containsEntry("window", 20L).containsEntry("mode", "b");
    }

    @Test
    void expandRejectsBeyondHardCap() {
        // 独立宽界 schema（免 SCHEMA 窄界先触「超出范围」）：17³ = 4913 > 2000
        List<StrategyParam> wide = List.of(
                StrategyParam.floatParam("a", "a", 1.0, 0.0, 100.0, 1.0),
                StrategyParam.floatParam("b", "b", 1.0, 0.0, 100.0, 1.0),
                StrategyParam.floatParam("c", "c", 1.0, 0.0, 100.0, 1.0));
        List<Object> many = new java.util.ArrayList<>();
        for (double v = 0; v <= 16; v++) {
            many.add(v);
        }
        assertThatThrownBy(() -> ParamGrid.expandParamGrid(wide, Map.of(
                "a", new ParamGrid.GridSpec.Values(many),
                "b", new ParamGrid.GridSpec.Values(many),
                "c", new ParamGrid.GridSpec.Values(many))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超过上限");
    }

    @Test
    void objectiveValueNormalizesDirectionAndBadValues() {
        Map<String, Object> stats = new java.util.HashMap<>();
        stats.put("sortino", 1.5);
        stats.put("avg_holding_days", 3.0);
        stats.put("win_rate", "bad");
        stats.put("empty", null);
        assertThat(ParamGrid.objectiveValue(stats::get, "sortino", "max")).isEqualTo(1.5);
        assertThat(ParamGrid.objectiveValue(stats::get, "avg_holding_days", "min"))
                .isEqualTo(-3.0);
        assertThat(ParamGrid.objectiveValue(stats::get, "win_rate", "max"))
                .isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(ParamGrid.objectiveValue(stats::get, "empty", "max"))
                .isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(ParamGrid.objectiveValue(stats::get, "missing", "max"))
                .isEqualTo(Double.NEGATIVE_INFINITY);
    }

    @Test
    void defaultDirectionOnlyMinimizesHoldingDays() {
        assertThat(ParamGrid.defaultDirection("avg_holding_days")).isEqualTo("min");
        assertThat(ParamGrid.defaultDirection("max_drawdown")).isEqualTo("max");
        assertThat(ParamGrid.defaultDirection("sortino")).isEqualTo("max");
    }
}
