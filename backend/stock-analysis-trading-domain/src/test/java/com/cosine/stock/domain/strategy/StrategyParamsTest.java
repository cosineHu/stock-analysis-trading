package com.cosine.stock.domain.strategy;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 参数 schema fail-closed 校验（票 M2-06 AC1）：未知键/类型错/越界/必填缺失
 * 一律抛出；校验通过后值集完备（缺省填充）。
 */
class StrategyParamsTest {

    private static final List<StrategyParam> SCHEMA = List.of(
            StrategyParam.bool("use_filter", "开关", true),
            StrategyParam.intParam("count", "数量", 3, 1, 10),
            StrategyParam.floatParam("ratio", "比率", 1.2, 0.5, 5.0, 0.1));

    @Test
    void fillsDefaultsAndTypes() {
        StrategyParams p = StrategyParams.of(SCHEMA, Map.of("count", 5));
        assertThat(p.bool("use_filter")).isTrue();
        assertThat(p.integer("count")).isEqualTo(5);
        assertThat(p.decimal("ratio")).isEqualTo(1.2);
    }

    @Test
    void rejectsUnknownKeys() {
        assertThatThrownBy(() -> StrategyParams.of(SCHEMA, Map.of("nosuch", 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown strategy param: nosuch");
    }

    @Test
    void rejectsWrongTypes() {
        assertThatThrownBy(() -> StrategyParams.of(SCHEMA, Map.of("use_filter", "true")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("use_filter");
        assertThatThrownBy(() -> StrategyParams.of(SCHEMA, Map.of("count", 2.5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StrategyParams.of(SCHEMA, Map.of("ratio", "1.2")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOutOfRange() {
        assertThatThrownBy(() -> StrategyParams.of(SCHEMA, Map.of("count", 11)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("above max");
        assertThatThrownBy(() -> StrategyParams.of(SCHEMA, Map.of("ratio", 0.4)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("below min");
    }

    @Test
    void integralDoublesAcceptedForIntParams() {
        // JSON 反序列化常见形态：int 以 double 承载
        Map<String, Object> raw = new HashMap<>();
        raw.put("count", 4.0);
        assertThat(StrategyParams.of(SCHEMA, raw).integer("count")).isEqualTo(4);
        raw.put("count", 4.5);
        assertThatThrownBy(() -> StrategyParams.of(SCHEMA, raw))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requiredMapMissingFailsOptionalMapDefaults() {
        List<StrategyParam> schema = List.of(
                StrategyParam.requiredMap("scoring", "必填映射"),
                StrategyParam.optionalMap("directions", "可选映射"));
        assertThatThrownBy(() -> StrategyParams.of(schema, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing required strategy param: scoring");
        Map<String, Object> raw = new HashMap<>();
        raw.put("scoring", Map.of("change_pct", 1.0));
        StrategyParams p = StrategyParams.of(schema, raw);
        assertThat(p.map("scoring")).containsEntry("change_pct", 1.0);
        assertThat(p.map("directions")).isEmpty();
    }
}
