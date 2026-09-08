package com.cosine.stock.testfix;

import com.cosine.stock.domain.factor.CompiledFormula;
import com.cosine.stock.domain.factor.FactorDsl;
import com.cosine.stock.domain.factor.FactorDslError;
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
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M4-05 实逻辑 golden：DSL 编译器/求值器（{@link FactorDsl}）对拍 vendored TSP
 * {@code app/factors/dsl.py} 真跑产物（dsl-golden.json，生成脚本
 * {@code scripts/testfix/generate_factor_dsl_golden.py}，baseline e9359c4fa77e）。
 *
 * <p>期望面（三层）：
 * <ul>
 *   <li><b>58 个值用例</b>：25 算子逐个 + 复合/两阶段截面←时序/Kleene 逻辑/
 *       null 传播边界，逐值对拍（NaN≡null 等价 + 相对容差 1e-9）；</li>
 *   <li><b>编译元数据</b>：dependencies/referenced_factors/warmup_bars/
 *       cross_sectional 与 TSP compile_formula 逐字段一致；</li>
 *   <li><b>28 个错误用例</b>：E001–E016 错误码族逐码对齐（含 first_code 与
 *       offset——可编程判别契约）。</li>
 * </ul>
 *
 * <p>面板双份：main（3 symbol × 12 日，含 NaN/并列/负值/零分母）与 tsp
 * （tests/test_factor_dsl.py _panel() 原样复刻——TSP 测试向量直接作 golden）。
 */
class FactorDslGoldenTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double TOLERANCE = 1e-9;
    private static final double ABS_FLOOR = 1e-12;

    static JsonNode golden;
    static Map<String, FactorMatrix> panels;
    static FactorRegistry registry;

    @BeforeAll
    static void load() throws Exception {
        golden = JSON.readTree(FactorDslGoldenTest.class.getResource("/factors/dsl-golden.json"));
        panels = new LinkedHashMap<>();
        for (String name : List.of("main", "tsp")) {
            JsonNode p = golden.path("panels").path(name);
            List<String> symbols = new ArrayList<>();
            List<LocalDate> dates = new ArrayList<>();
            for (JsonNode s : p.path("symbols")) {
                symbols.add(s.asText());
            }
            for (JsonNode d : p.path("dates")) {
                dates.add(LocalDate.parse(d.asText()));
            }
            Map<String, double[]> columns = new LinkedHashMap<>();
            p.path("columns").fields().forEachRemaining(e -> {
                double[] values = new double[symbols.size()];
                for (int i = 0; i < values.length; i++) {
                    JsonNode v = e.getValue().get(i);
                    values[i] = v == null || v.isNull() ? Double.NaN : v.asDouble();
                }
                columns.put(e.getKey(), values);
            });
            panels.put(name, FactorMatrix.of(symbols, dates, columns));
        }
        registry = FactorRegistry.withBuiltinDefaults();
    }

    @Test
    void valueCasesMatchTspCompileAndEval() {
        int count = 0;
        for (JsonNode caseNode : golden.path("cases")) {
            String formula = caseNode.path("formula").asText();
            FactorMatrix matrix = panels.get(caseNode.hasNonNull("panel") ? "tsp" : "main");
            CompiledFormula compiled = FactorDsl.compile(formula, registry);

            assertThat(compiled.ok())
                    .as("编译通过: %s", formula)
                    .isTrue();
            assertThat(compiled.dependencies())
                    .as("依赖: %s", formula)
                    .isEqualTo(sorted(caseNode.path("dependencies")));
            assertThat(compiled.referencedFactors())
                    .as("引用因子: %s", formula)
                    .isEqualTo(sorted(caseNode.path("referenced_factors")));
            assertThat(compiled.warmupBars())
                    .as("预热: %s", formula)
                    .isEqualTo(caseNode.path("warmup_bars").asInt());
            assertThat(compiled.crossSectional())
                    .as("截面标记: %s", formula)
                    .isEqualTo(caseNode.path("cross_sectional").asBoolean());

            double[] actual = compiled.expression().eval(matrix);
            JsonNode expected = caseNode.path("values");
            assertThat(actual).hasSize(expected.size());
            for (int i = 0; i < actual.length; i++) {
                Double e = expected.get(i).isNull() ? null : expected.get(i).asDouble();
                Double a = Double.isNaN(actual[i]) ? null : actual[i];
                String diff = mismatch(e, a);
                assertThat(diff)
                        .as("%s [%d]", formula, i)
                        .isNull();
            }
            count++;
        }
        assertThat(count).isEqualTo(58);
    }

    @Test
    void errorCasesMatchTspCodes() {
        int count = 0;
        for (JsonNode caseNode : golden.path("errors")) {
            String formula = caseNode.path("formula").asText();
            CompiledFormula compiled = FactorDsl.compile(formula, registry);
            assertThat(compiled.ok())
                    .as("编译失败: %s", formula)
                    .isFalse();
            Set<String> codes = new TreeSet<>();
            compiled.errors().forEach(e -> codes.add(e.code()));
            assertThat(codes)
                    .as("错误码集: %s", formula)
                    .isEqualTo(sorted(caseNode.path("codes")));
            assertThat(compiled.errors().get(0).code())
                    .as("首错误码: %s", formula)
                    .isEqualTo(caseNode.path("first_code").asText());
            assertThat(compiled.errors().get(0).offset())
                    .as("首错误偏移: %s", formula)
                    .isEqualTo(caseNode.path("first_offset").asInt());
            count++;
        }
        assertThat(count).isEqualTo(28);
    }

    /** 错误 payload 形状（TSP to_dict 键：code/message/position.offset/line/detail）。 */
    @Test
    void errorPayloadShape() {
        CompiledFormula compiled = FactorDsl.compile("rank(ts_delta(close, -5))", registry);
        assertThat(compiled.ok()).isFalse();
        FactorDslError first = compiled.errors().get(0);
        Map<String, Object> payload = first.toPayload();
        assertThat(payload.get("code")).isEqualTo("E005");
        assertThat((String) payload.get("message")).isNotEmpty();
        assertThat(payload).containsKey("position");
        @SuppressWarnings("unchecked")
        Map<String, Object> position = (Map<String, Object>) payload.get("position");
        assertThat(position).containsKey("offset");
    }

    private static Set<String> sorted(JsonNode array) {
        Set<String> out = new TreeSet<>();
        array.forEach(v -> out.add(v.asText()));
        return out;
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
