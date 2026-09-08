package com.cosine.stock.testfix;

import com.cosine.stock.domain.factor.FactorMaterializer;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M4-05 虚拟因子值 golden：注册表 52 个 virtual 因子的求值路径
 * （{@link FactorMaterializer}：spec.expression 编译求值 + ret_skew_20d/
 * up_days_20d 原生计算器）对拍 vendored TSP {@code app/strategy/scoring.py}
 * {@code scoring_value_expr} 真跑产物（virtual-golden.json，baseline e9359c4fa77e）。
 *
 * <p>面板 = 全部依赖列合成值（250 日——最长窗口 240 可填满；含 warmup null
 * 形态与中段 null 污染行），即「TSP 虚拟因子补算路径」的直接对拍：TSP 的
 * Polars Expr 语义在本仓由注册表 DSL 表达式 + 两个原生计算器承载，禁止第二套
 * 计算逻辑的约束由此测试锁定（trial/检验/评分共用 FactorMaterializer 单路径）。
 */
class FactorVirtualGoldenTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double TOLERANCE = 1e-9;
    private static final double ABS_FLOOR = 1e-12;

    static JsonNode golden;
    static FactorMatrix panel;
    static FactorRegistry registry;

    @BeforeAll
    static void load() throws Exception {
        golden = JSON.readTree(FactorVirtualGoldenTest.class.getResource("/factors/virtual-golden.json"));
        JsonNode p = golden.path("panel");
        List<String> symbols = new ArrayList<>();
        List<LocalDate> dates = new ArrayList<>();
        p.path("symbols").forEach(s -> symbols.add(s.asText()));
        p.path("dates").forEach(d -> dates.add(LocalDate.parse(d.asText())));
        Map<String, double[]> columns = new LinkedHashMap<>();
        p.path("columns").fields().forEachRemaining(e -> {
            double[] values = new double[symbols.size()];
            for (int i = 0; i < values.length; i++) {
                JsonNode v = e.getValue().get(i);
                values[i] = v == null || v.isNull() ? Double.NaN : v.asDouble();
            }
            columns.put(e.getKey(), values);
        });
        panel = FactorMatrix.of(symbols, dates, columns);
        registry = FactorRegistry.withBuiltinDefaults();
    }

    @Test
    void allVirtualFactorsMatchTspScoringValueExpr() {
        JsonNode factors = golden.path("factors");
        assertThat(factors.size()).isEqualTo(52);
        int compared = 0;
        for (JsonNode f : factors) {
            String id = f.path("id").asText();
            FactorMatrix materialized = FactorMaterializer.materialize(panel, List.of(id), registry);
            double[] actual = materialized.column(id);
            assertThat(actual)
                    .as("物化产出: %s", id)
                    .isNotNull();
            JsonNode expected = f.path("values");
            assertThat(actual).hasSize(expected.size());
            for (int i = 0; i < actual.length; i++) {
                Double e = expected.get(i).isNull() ? null : expected.get(i).asDouble();
                Double a = Double.isNaN(actual[i]) ? null : actual[i];
                String diff = mismatch(e, a);
                assertThat(diff).as("%s [%d]", id, i).isNull();
            }
            compared++;
        }
        assertThat(compared).isEqualTo(52);
    }

    private static String mismatch(Double expected, Double actual) {
        boolean eNull = expected == null;
        boolean aNull = actual == null;
        if (eNull || aNull) {
            return eNull && aNull ? null : "null/NaN 语义不等价 (expected=" + expected + ", actual=" + actual + ")";
        }
        double ev = expected;
        double av = actual;
        if (ev == av || Math.abs(ev - av) <= ABS_FLOOR
                || Math.abs(ev - av) / Math.max(Math.abs(ev), Math.abs(av)) <= TOLERANCE) {
            return null;
        }
        return "相对容差超限 expected=" + ev + ", actual=" + av;
    }
}
