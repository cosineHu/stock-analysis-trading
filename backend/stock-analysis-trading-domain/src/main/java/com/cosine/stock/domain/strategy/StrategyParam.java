package com.cosine.stock.domain.strategy;

import java.util.Map;
import java.util.Objects;

/**
 * 策略参数 schema 项（票 M2-06）：id/label/type/required/default/min/max/step，
 * 逐字段对齐 TSP builtin META["params"]（min/max 为闭区间，step 为前端步进元数据，
 * 不参与服务端校验——与 TSP compute_signals 只读 min/max 的口径一致）。
 *
 * @param id           参数 id（snake_case，与 TSP params[].id 一致）
 * @param label        展示名
 * @param type         参数类型
 * @param required     是否必填（TSP builtin 参数均带 default → required=false）
 * @param defaultValue 缺省值（required=false 时非 null；BOOL→Boolean、INT→Integer、
 *                     FLOAT→Double、MAP→Map）
 * @param min          闭区间下界（可为 null = 不设界）
 * @param max          闭区间上界（可为 null = 不设界）
 * @param step         前端步进（元数据，可为 null）
 */
public record StrategyParam(
        String id,
        String label,
        StrategyParamType type,
        boolean required,
        Object defaultValue,
        Double min,
        Double max,
        Double step) {

    public StrategyParam {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(type, "type");
        if (!required && defaultValue == null) {
            throw new IllegalArgumentException("optional param needs a default: " + id);
        }
    }

    /** bool 参数（TSP type=bool，default 必填）。 */
    public static StrategyParam bool(String id, String label, boolean defaultValue) {
        return new StrategyParam(id, label, StrategyParamType.BOOL, false, defaultValue, null, null, null);
    }

    /** int 参数（TSP type=int，闭区间 [min,max]）。 */
    public static StrategyParam intParam(String id, String label, int defaultValue, int min, int max) {
        return new StrategyParam(id, label, StrategyParamType.INT, false, defaultValue,
                (double) min, (double) max, 1.0);
    }

    /** float 参数（TSP type=float，闭区间 [min,max] + 前端步进）。 */
    public static StrategyParam floatParam(String id, String label, double defaultValue,
                                           double min, double max, double step) {
        return new StrategyParam(id, label, StrategyParamType.FLOAT, false, defaultValue, min, max, step);
    }

    /** string 参数（对齐 TSP type=select；取值合法性由使用方 fail-closed）。 */
    public static StrategyParam string(String id, String label, String defaultValue) {
        return new StrategyParam(id, label, StrategyParamType.STRING, false, defaultValue,
                null, null, null);
    }

    /** 必填 map 参数（本侧扩展：factor_rank_research 的 scoring/directions）。 */
    public static StrategyParam requiredMap(String id, String label) {
        return new StrategyParam(id, label, StrategyParamType.MAP, true, null, null, null, null);
    }

    /** 可选 map 参数。 */
    public static StrategyParam optionalMap(String id, String label) {
        return new StrategyParam(id, label, StrategyParamType.MAP, false, Map.of(), null, null, null);
    }
}
