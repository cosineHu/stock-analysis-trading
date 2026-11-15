package com.cosine.stock.domain.strategy.optimize;

import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParamType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 参数网格搜索核（§四十三，上游 optimizer.py 数学段逐语义移植）：网格 spec 三型
 * （显式列表 / {@code values} / {@code min,max,step} 展开）、候选逐值校验（schema
 * 闭区间 fail-closed）、笛卡尔积展开（组合数硬上限 2000 防爆炸）、目标值归一
 * （越大越好空间，缺/坏值 = 最差）与方向推导。
 *
 * <p>组合 = 被扫参数的 {@code {param_id: value}}（未扫参数走 base_params 固定，
 * 由编排层合并 {@link com.cosine.stock.domain.strategy.StrategyParams#of}）。
 */
public final class ParamGrid {

    /** 组合数硬上限——每组一次回测，过大直接拒绝。 */
    public static final int GRID_MAX_COMBINATIONS = 2000;

    /** 需最小化的目标（值越小越好）；其余默认最大化。max_drawdown/mc_maxdd_* 为
     * 负值，最大化带符号值 = 回撤越小越好，仍归 max。 */
    private static final Set<String> MINIMIZE_OBJECTIVES = Set.of("avg_holding_days");

    /** 网格 spec：显式候选列表或 min/max/step 区间（上游 dict/list 对偶）。 */
    public sealed interface GridSpec {
        record Values(List<Object> values) implements GridSpec {
        }

        /** 数值区间展开（含端点；step 缺省回退 schema.step）。 */
        record Range(Double min, Double max, Double step) implements GridSpec {
        }
    }

    private ParamGrid() {
    }

    /** 默认方向：avg_holding_days → min，其余 → max。 */
    public static String defaultDirection(String objective) {
        return MINIMIZE_OBJECTIVES.contains(objective) ? "min" : "max";
    }

    /**
     * 从 stats 提取目标值并转为「越大越好」的可比分数；null/非数/NaN/Inf = 最差
     * （上游 objective_value 同语义；min 方向取负）。
     */
    public static double objectiveValue(Function<String, Object> statsGetter,
                                        String objective, String direction) {
        Object raw = statsGetter.apply(objective);
        if (raw == null) {
            return Double.NEGATIVE_INFINITY;
        }
        double v;
        try {
            v = switch (raw) {
                case Number n -> n.doubleValue();
                default -> Double.parseDouble(String.valueOf(raw));
            };
        } catch (NumberFormatException e) {
            return Double.NEGATIVE_INFINITY;
        }
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return Double.NEGATIVE_INFINITY;
        }
        return "min".equals(direction) ? -v : v;
    }

    /** 解析某参数的候选值列表并逐个校验（上游 _candidates_for 逐语义）。 */
    public static List<Object> candidatesFor(String paramId, GridSpec spec, StrategyParam meta) {
        StrategyParamType type = meta.type();
        List<Object> raw;
        if (spec instanceof GridSpec.Values values) {
            raw = values.values();
        } else if (spec instanceof GridSpec.Range range) {
            if (type != StrategyParamType.FLOAT && type != StrategyParamType.INT) {
                throw new IllegalArgumentException("参数 '" + paramId + "' 为 " + type
                        + " 型, 不支持 min/max/step 展开, 请给候选值列表");
            }
            double step = range.step() != null ? range.step()
                    : meta.step() != null ? meta.step() : Double.NaN;
            if (Double.isNaN(step) || step <= 0) {
                throw new IllegalArgumentException("参数 '" + paramId + "' 的 step 必须为正数");
            }
            double lo = range.min() != null ? range.min() : meta.min() != null ? meta.min() : 0.0;
            double hi = range.max() != null ? range.max() : meta.max() != null ? meta.max() : 0.0;
            if (hi < lo) {
                throw new IllegalArgumentException("参数 '" + paramId + "' 的 max < min");
            }
            // 整数计数生成候选避免浮点累加误差丢端点；步数向下取整（1e-9 容差保住
            // 整除端点——上游同款注释语义）
            int nSteps = (int) ((hi - lo) / step + 1e-9);
            raw = new ArrayList<>(nSteps + 1);
            for (int i = 0; i <= nSteps; i++) {
                raw.add(Math.round((lo + i * step) * 1.0e10) / 1.0e10);
            }
        } else {
            throw new IllegalArgumentException(
                    "参数 '" + paramId + "' 的网格 spec 必须是列表或 {min,max,step} 区间");
        }
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("参数 '" + paramId + "' 的候选值为空");
        }
        List<Object> out = new ArrayList<>();
        for (Object val : raw) {
            if (type == StrategyParamType.FLOAT || type == StrategyParamType.INT) {
                double num;
                try {
                    num = switch (val) {
                        case Number n -> n.doubleValue();
                        default -> Double.parseDouble(String.valueOf(val));
                    };
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(
                            "参数 '" + paramId + "' 的候选值 " + val + " 不是数字");
                }
                if (meta.min() != null && num < meta.min() - 1e-9) {
                    throw new IllegalArgumentException(
                            "参数 '" + paramId + "' 的候选值 " + num + " 超出范围 (< min " + meta.min() + ")");
                }
                if (meta.max() != null && num > meta.max() + 1e-9) {
                    throw new IllegalArgumentException(
                            "参数 '" + paramId + "' 的候选值 " + num + " 超出范围 (> max " + meta.max() + ")");
                }
                out.add(type == StrategyParamType.INT ? (Object) (long) Math.round(num) : num);
            } else if (type == StrategyParamType.BOOL) {
                out.add(val instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(val)));
            } else {
                // STRING（上游 select）：本仓 StrategyParam 无 options 元数据——
                // 取值合法性由策略 evaluate fail-closed（§四十三 偏差记录）
                out.add(val);
            }
        }
        // 去重保序
        Set<Object> seen = new LinkedHashSet<>();
        List<Object> uniq = new ArrayList<>();
        for (Object v : out) {
            if (seen.add(v)) {
                uniq.add(v);
            }
        }
        return uniq;
    }

    /** 校验整个 param_grid，返回 {param_id: [候选值...]}（上游 _grid_candidates）。 */
    public static Map<String, List<Object>> gridCandidates(List<StrategyParam> paramsMeta,
                                                           Map<String, GridSpec> paramGrid) {
        if (paramGrid == null || paramGrid.isEmpty()) {
            throw new IllegalArgumentException("参数网格为空, 至少需要一个可扫参数");
        }
        Map<String, StrategyParam> byId = new LinkedHashMap<>();
        for (StrategyParam p : paramsMeta) {
            byId.put(p.id(), p);
        }
        Map<String, List<Object>> result = new LinkedHashMap<>();
        for (Map.Entry<String, GridSpec> e : paramGrid.entrySet()) {
            StrategyParam meta = byId.get(e.getKey());
            if (meta == null) {
                throw new IllegalArgumentException("参数 '" + e.getKey() + "' 在该策略中不存在");
            }
            result.put(e.getKey(), candidatesFor(e.getKey(), e.getValue(), meta));
        }
        return result;
    }

    /** 组合总数（笛卡尔积），用于爆炸预判（前端预检同款）。 */
    public static int countCombinations(List<StrategyParam> paramsMeta,
                                        Map<String, GridSpec> paramGrid) {
        int total = 1;
        for (List<Object> vals : gridCandidates(paramsMeta, paramGrid).values()) {
            total *= vals.size();
        }
        return total;
    }

    /**
     * 校验并展开为参数组合列表（每个组合仅含被扫参数）；超过
     * {@link #GRID_MAX_COMBINATIONS} 直接拒绝。组合序 = 笛卡尔积字典序
     * （首参数最外层）——plateau 邻域「首次出现序即候选序」依赖此序。
     */
    public static List<Map<String, Object>> expandParamGrid(List<StrategyParam> paramsMeta,
                                                            Map<String, GridSpec> paramGrid) {
        Map<String, List<Object>> cands = gridCandidates(paramsMeta, paramGrid);
        long total = 1;
        for (List<Object> vals : cands.values()) {
            total *= vals.size();
        }
        if (total > GRID_MAX_COMBINATIONS) {
            throw new IllegalArgumentException(
                    "参数组合数 " + total + " 超过上限 " + GRID_MAX_COMBINATIONS
                            + ", 请增大 step 或缩小范围");
        }
        List<String> keys = new ArrayList<>(cands.keySet());
        List<Map<String, Object>> combos = new ArrayList<>();
        int[] index = new int[keys.size()];
        if (keys.isEmpty()) {
            return combos;
        }
        while (true) {
            Map<String, Object> combo = new LinkedHashMap<>();
            for (int i = 0; i < keys.size(); i++) {
                combo.put(keys.get(i), cands.get(keys.get(i)).get(index[i]));
            }
            combos.add(combo);
            int pos = keys.size() - 1;
            while (pos >= 0) {
                index[pos]++;
                if (index[pos] < cands.get(keys.get(pos)).size()) {
                    break;
                }
                index[pos] = 0;
                pos--;
            }
            if (pos < 0) {
                break;
            }
        }
        return combos;
    }
}
