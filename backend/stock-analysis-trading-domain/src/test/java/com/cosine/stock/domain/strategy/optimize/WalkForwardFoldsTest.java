package com.cosine.stock.domain.strategy.optimize;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 滚动 fold 切分与 OOS 聚合核（§四十三，上游 walkforward.py 对拍）：泄漏隔断
 * （test_start = train_end+1）、放不下一折抛、复利/退化/一致性、四舍五入四位。
 */
class WalkForwardFoldsTest {

    @Test
    void foldsLeaveOneDayLeakageBarrierAndStopAtEnd() {
        // train=10 test=5 step=10：首折 train [0,10] test [11,16]（barrier +1 天）
        List<WalkForwardFolds.Fold> folds = WalkForwardFolds.generateFolds(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31), 10, 5, 10);
        assertThat(folds).hasSize(2);
        assertThat(folds.get(0).trainStart()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(folds.get(0).trainEnd()).isEqualTo(LocalDate.of(2026, 1, 11));
        assertThat(folds.get(0).testStart()).isEqualTo(LocalDate.of(2026, 1, 12));  // 隔断日
        assertThat(folds.get(0).testEnd()).isEqualTo(LocalDate.of(2026, 1, 17));
        assertThat(folds.get(1).trainStart()).isEqualTo(LocalDate.of(2026, 1, 11));
        // 第二折 test_end = 1+10+1+5=17+10=27 ≤ 31 ✓，第三折 27+10=37 > 31 停
        assertThat(folds.get(1).testEnd()).isEqualTo(LocalDate.of(2026, 1, 27));
    }

    @Test
    void rejectsNonPositiveAndTooShortSpan() {
        assertThatThrownBy(() -> WalkForwardFolds.generateFolds(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31), 0, 5, 10))
                .hasMessageContaining("必须为正");
        assertThatThrownBy(() -> WalkForwardFolds.generateFolds(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 10), 10, 5, 10))
                .hasMessageContaining("不足以切出至少一折");
    }

    private static Map<String, Object> fold(int index, LocalDate testEnd,
                                            double oosReturn, Double isScore, Double oosObj) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("index", index);
        f.put("test_end", testEnd);
        f.put("oos_return", oosReturn);
        f.put("is_score", isScore);
        f.put("oos_obj", oosObj);
        return f;
    }

    @Test
    void aggregateCompoundsAndComputesDegradation() {
        // 两折 OOS 10% / -5%：复利 1.1×0.95=1.045 → return 0.045；一致性 0.5
        List<Map<String, Object>> folds = List.of(
                fold(0, LocalDate.of(2026, 3, 1), 0.10, 2.0, 1.5),
                fold(1, LocalDate.of(2026, 6, 1), -0.05, 1.0, 0.5));
        Map<String, Object> out = WalkForwardFolds.aggregateOos(folds, "max",
                f -> (Integer) f.get("index"),
                f -> (LocalDate) f.get("test_end"),
                f -> (Double) f.get("oos_return"),
                f -> (Double) f.get("is_score"),
                f -> (Double) f.get("oos_obj"));
        assertThat(out.get("n_folds")).isEqualTo(2);
        assertThat((double) out.get("compounded_oos_return")).isEqualTo(0.045);
        assertThat((double) out.get("consistency")).isEqualTo(0.5);
        // degradation = (2.0+1.0)/2 − (1.5+0.5)/2 = 1.5−1.0 = 0.5（正 = 过拟合信号）
        assertThat((double) out.get("degradation")).isEqualTo(0.5);
        assertThat((double) out.get("avg_is_objective")).isEqualTo(1.5);
        // 复利净值曲线最后点 = 1.045
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> curve = (List<Map<String, Object>>) out.get("oos_equity_curve");
        assertThat(curve).hasSize(2);
        assertThat((double) curve.get(1).get("value")).isEqualTo(1.045);
    }

    @Test
    void minDirectionDegradationNormalizesBothSides() {
        // min 目标：IS 2.0 OOS 1.0 → norm 取负 → degradation = -2 − (-1) = -1
        List<Map<String, Object>> folds = List.of(
                fold(0, LocalDate.of(2026, 3, 1), 0.10, 2.0, 1.0));
        Map<String, Object> out = WalkForwardFolds.aggregateOos(folds, "min",
                f -> (Integer) f.get("index"),
                f -> (LocalDate) f.get("test_end"),
                f -> (Double) f.get("oos_return"),
                f -> (Double) f.get("is_score"),
                f -> (Double) f.get("oos_obj"));
        assertThat((double) out.get("degradation")).isEqualTo(-1.0);
    }

    @Test
    void emptyFoldsDegradeToZeroSummary() {
        Map<String, Object> out = WalkForwardFolds.aggregateOos(List.of(), "max",
                f -> 0, f -> null, f -> 0.0, f -> null, f -> null);
        assertThat(out.get("n_folds")).isEqualTo(0);
        assertThat((double) out.get("compounded_oos_return")).isEqualTo(0.0);
        assertThat(out.get("degradation")).isNull();
        assertThat(out.get("consistency")).isEqualTo(0.0);
    }
}
