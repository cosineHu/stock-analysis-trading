package com.cosine.stock.domain.strategy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 已校验的策略参数（票 M2-06，fail-closed）。
 *
 * <p>{@link #of(List, Map)} 依 schema 校验原始参数映射（screener/API 传入）：
 * <ul>
 *   <li>schema 外的未知键 → {@link IllegalArgumentException}（不静默丢弃）；</li>
 *   <li>类型不符（BOOL→Boolean / INT→整数值 Number / FLOAT→Number / MAP→Map）→ 抛；</li>
 *   <li>越界（min/max 闭区间）→ 抛；</li>
 *   <li>必填缺失 → 抛；可选缺失 → 取 schema 缺省值。</li>
 * </ul>
 * 校验通过后值集完备（含缺省），策略实现只读不判空。
 */
public final class StrategyParams {

    private final Map<String, Object> values;

    private StrategyParams(Map<String, Object> values) {
        this.values = values;
    }

    /** 依 schema 校验并装配（fail-closed，见类注释）。 */
    public static StrategyParams of(List<StrategyParam> schema, Map<String, Object> raw) {
        Map<String, StrategyParam> byId = new LinkedHashMap<>();
        for (StrategyParam p : schema) {
            byId.put(p.id(), p);
        }
        Map<String, Object> validated = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            StrategyParam p = byId.get(e.getKey());
            if (p == null) {
                throw new IllegalArgumentException("unknown strategy param: " + e.getKey());
            }
            validated.put(p.id(), validate(p, e.getValue()));
        }
        for (StrategyParam p : schema) {
            if (!validated.containsKey(p.id())) {
                if (p.required()) {
                    throw new IllegalArgumentException("missing required strategy param: " + p.id());
                }
                validated.put(p.id(), p.defaultValue());
            }
        }
        return new StrategyParams(validated);
    }

    /** 全缺省参数（所有 schema 项非必填时）。 */
    public static StrategyParams defaults(List<StrategyParam> schema) {
        return of(schema, Map.of());
    }

    private static Object validate(StrategyParam p, Object value) {
        if (value == null) {
            throw new IllegalArgumentException("strategy param must not be null: " + p.id());
        }
        switch (p.type()) {
            case BOOL -> {
                if (!(value instanceof Boolean)) {
                    throw typeMismatch(p, value);
                }
                return value;
            }
            case INT -> {
                long v = asIntegral(p, value);
                checkRange(p, v);
                return (int) v;
            }
            case FLOAT -> {
                if (!(value instanceof Number n)) {
                    throw typeMismatch(p, value);
                }
                double v = n.doubleValue();
                if (!Double.isFinite(v)) {
                    throw typeMismatch(p, value);
                }
                checkRange(p, v);
                return v;
            }
            case MAP -> {
                if (!(value instanceof Map<?, ?> m)) {
                    throw typeMismatch(p, value);
                }
                return m;
            }
            case STRING -> {
                if (!(value instanceof String s) || s.isEmpty()) {
                    throw typeMismatch(p, value);
                }
                return s;
            }
            default -> throw new IllegalStateException("unhandled param type " + p.type());
        }
    }

    private static long asIntegral(StrategyParam p, Object value) {
        if (value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte) {
            return ((Number) value).longValue();
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                return (long) d;
            }
        }
        throw typeMismatch(p, value);
    }

    private static void checkRange(StrategyParam p, double v) {
        if (p.min() != null && v < p.min()) {
            throw new IllegalArgumentException(
                    "strategy param %s=%s below min %s".formatted(p.id(), v, p.min()));
        }
        if (p.max() != null && v > p.max()) {
            throw new IllegalArgumentException(
                    "strategy param %s=%s above max %s".formatted(p.id(), v, p.max()));
        }
    }

    private static IllegalArgumentException typeMismatch(StrategyParam p, Object value) {
        return new IllegalArgumentException(
                "strategy param %s expects %s, got %s (%s)".formatted(
                        p.id(), p.type(), value, value.getClass().getSimpleName()));
    }

    public boolean bool(String id) {
        return (Boolean) values.get(id);
    }

    public int integer(String id) {
        return (Integer) values.get(id);
    }

    public double decimal(String id) {
        return (Double) values.get(id);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> map(String id) {
        return (Map<String, Object>) values.get(id);
    }

    public String string(String id) {
        return (String) values.get(id);
    }

    /** 只读值视图（ticket 07 screener 透传展示用）。 */
    public Map<String, Object> asMap() {
        return Map.copyOf(values);
    }
}
