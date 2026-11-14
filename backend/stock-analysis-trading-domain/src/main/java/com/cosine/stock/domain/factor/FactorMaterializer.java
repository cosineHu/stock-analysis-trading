package com.cosine.stock.domain.factor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 注册因子物化器（票 M4-05，TSP materialize_scoring_columns 的 Java 对应物）。
 *
 * <p>把请求的注册因子（含 virtual）求值为面板列，供 DSL 编译产物以列引用消费
 * （dsl.py 设计约束：「引用的注册因子不内联表达式——统一物化成列，运行期缺列
 * fail-closed」）。求值路径与 trial/检验共用同一条：virtual 走 spec.expression
 * 编译求值（语义由 virtual-golden.json 对 TSP scoring_value_expr 逐值锁定），
 * 少数 null 传播语义无法以 DSL 精确表达者走本类原生计算器（ret_skew_20d /
 * up_days_20d）。
 */
public final class FactorMaterializer {

    private FactorMaterializer() {
    }

    /**
     * 在面板上物化指定因子（已是面板列的跳过；依赖缺失或无法求值的因子静默
     * 跳过——下游以缺列 fail-closed 表达，与 TSP materialize 语义一致）。
     * virtual/custom/composite 同走表达式路径（TSP materialize_scoring_columns
     * 同语义）；<b>票 M4-07 起：custom/composite 的 DSL 直接引用（referenced
     * factors）先递归物化再求值——链式引用（复合引用自定义再引用虚拟）一次
     * 调用补齐</b>。返回派生面板（原列共享，新增列追加）。
     */
    public static FactorMatrix materialize(FactorMatrix matrix, Iterable<String> factorIds,
                                           FactorRegistry registry) {
        MutableMatrix working = new MutableMatrix(matrix);
        Set<String> seen = new HashSet<>();
        for (String id : factorIds) {
            working = ensure(working, id, registry, seen);
        }
        return working.matrix();
    }

    /** 可物化种类（composite 为票 M4-06 接入）。 */
    private static final Set<FactorSpec.Kind> DERIVABLE_KINDS = Set.of(
            FactorSpec.Kind.VIRTUAL, FactorSpec.Kind.CUSTOM, FactorSpec.Kind.COMPOSITE);

    /** 递归物化单因子（引用链先补；环由注册面保存期拦截——此处 seen 防御）。 */
    private static MutableMatrix ensure(MutableMatrix working, String id, FactorRegistry registry,
                                        Set<String> seen) {
        if (working.matrix().hasColumn(id) || !seen.add(id)) {
            return working;
        }
        FactorSpec spec = registry.get(id);
        if (spec == null || !DERIVABLE_KINDS.contains(spec.kind())) {
            return working;
        }
        // 直接引用（custom 公式/composite 成员的注册因子）先物化（依赖列校验在 evaluate）
        if (spec.expression() != null) {
            CompiledFormula refs = FactorDsl.compile(spec.expression(), registry,
                    FactorInputs.PANEL_COLUMNS_SET);
            if (refs.ok()) {
                for (String ref : refs.referencedFactors()) {
                    working = ensure(working, ref, registry, seen);
                }
            }
        }
        double[] column = evaluate(spec, working.matrix(), registry);
        if (column != null) {
            working = working.with(id, column);
        }
        return working;
    }

    /** 物化过程中的可增长面板（浅包装——逐列追加，求值读走最新视图）。 */
    private static final class MutableMatrix {
        private FactorMatrix matrix;

        MutableMatrix(FactorMatrix matrix) {
            this.matrix = matrix;
        }

        FactorMatrix matrix() {
            return matrix;
        }

        MutableMatrix with(String id, double[] column) {
            matrix = matrix.withColumns(Map.of(id, column));
            return this;
        }
    }

    /** 单因子求值：DSL 表达式优先，无表达式走原生计算器；依赖缺失 → null。 */
    private static double[] evaluate(FactorSpec spec, FactorMatrix matrix, FactorRegistry registry) {
        for (String dep : spec.dependencies()) {
            if (!matrix.hasColumn(dep)) {
                return null;
            }
        }
        if (spec.expression() != null) {
            // 内置表达式在面板物理列上构造（TSP scoring_value_expr 同域）：
            // 标识符宇宙 = 基准列 + 面板列（用户面 DSL 不放开，E001 面不变）
            CompiledFormula compiled =
                    FactorDsl.compile(spec.expression(), registry, FactorInputs.PANEL_COLUMNS_SET);
            if (!compiled.ok()) {
                return null;    // 注册表内置表达式编译失败 = 编程错误，fail-closed
            }
            return compiled.expression().eval(matrix);
        }
        return switch (spec.id()) {
            case "ret_skew_20d" -> retSkew20d(matrix);
            case "up_days_20d" -> upDays20d(matrix);
            case "heat_rank_level" -> heatRankLevel(matrix);
            case "heat_rank_change" -> heatRankChange(matrix);
            default -> null;
        };
    }

    /**
     * heat_rank_level 原生计算器（票 M4-08，排名水平 = 1 / 热股榜排名）：值域
     * (0,1]，越大越热（排名 1 → 1.0），跨标的可比。表达式路径不可用——DSL 标识符
     * 宇宙为基准列 + 注册因子 id，heat_rank 是装载器注入的物理列而非注册因子
     * （ret_skew_20d 同款原生路径先例）。rank 缺值/非正 → NaN（null 不补零）。
     */
    private static double[] heatRankLevel(FactorMatrix matrix) {
        double[] rank = matrix.columnRaw(HeatColumns.RANK);
        double[] out = nanOf(rank.length);
        for (int i = 0; i < rank.length; i++) {
            if (!Double.isNaN(rank[i]) && rank[i] > 0) {
                out[i] = 1.0 / rank[i];
            }
        }
        return out;
    }

    /**
     * heat_rank_change 原生计算器（票 M4-08，排名变化率 = (前一日名次 − 当日名次)
     * / 前一日名次）：正值代表排名提升（名次变小）。窗口 = 相邻面板交易日（DSL
     * ts_delay(·,1) 同语义）；邻行缺值（快照累积稀疏日/冷启动）→ NaN——如实 null，
     * 不跨缺值日插补。段首行无前日 → NaN。
     */
    private static double[] heatRankChange(FactorMatrix matrix) {
        double[] rank = matrix.columnRaw(HeatColumns.RANK);
        double[] out = nanOf(rank.length);
        for (int s = 0; s < matrix.segmentCount(); s++) {
            int start = matrix.segmentStart(s);
            int end = matrix.segmentEnd(s);
            for (int t = start + 1; t < end; t++) {
                double prev = rank[t - 1];
                double cur = rank[t];
                if (!Double.isNaN(prev) && !Double.isNaN(cur) && prev != 0) {
                    out[t] = (prev - cur) / prev;
                }
            }
        }
        return out;
    }

    /**
     * ret_skew_20d 原生计算器（TSP scoring.py：close.pct_change().rolling_skew(20,
     * bias=True)）——窗口含 NaN → NaN；偏度 = m3/m2^1.5（总体矩 bias=True）。
     */
    private static double[] retSkew20d(FactorMatrix matrix) {
        double[] close = matrix.columnRaw("close");
        double[] change = dailyChange(close, matrix);
        double[] out = nanOf(close.length);
        for (int s = 0; s < matrix.segmentCount(); s++) {
            int start = matrix.segmentStart(s);
            int end = matrix.segmentEnd(s);
            for (int t = start + 19; t < end; t++) {
                double[] window = new double[20];
                boolean hasNaN = false;
                for (int i = 0; i < 20; i++) {
                    window[i] = change[t - 19 + i];
                    hasNaN |= Double.isNaN(window[i]);
                }
                if (hasNaN) {
                    continue;
                }
                out[t] = skewness(window);
            }
        }
        return out;
    }

    /**
     * up_days_20d 原生计算器（TSP scoring.py：(change &gt; 0).cast(Float64)
     * .rolling_sum(20)）——null 保留语义（NaN 比较为 NaN、布尔列 NaN 入窗污染
     * 整窗）无法以 if_else（null 条件落 else）精确表达，故原生。
     */
    private static double[] upDays20d(FactorMatrix matrix) {
        double[] close = matrix.columnRaw("close");
        double[] change = dailyChange(close, matrix);
        double[] out = nanOf(close.length);
        for (int s = 0; s < matrix.segmentCount(); s++) {
            int start = matrix.segmentStart(s);
            int end = matrix.segmentEnd(s);
            for (int t = start + 19; t < end; t++) {
                double sum = 0;
                boolean hasNaN = false;
                for (int i = 0; i < 20; i++) {
                    double v = change[t - 19 + i];
                    if (Double.isNaN(v)) {
                        hasNaN = true;
                        break;
                    }
                    sum += v > 0 ? 1.0 : 0.0;
                }
                if (!hasNaN) {
                    out[t] = sum;
                }
            }
        }
        return out;
    }

    /** 日收益 = close/close.shift(1) − 1（段内 shift；首行/NaN 邻域 → NaN）。 */
    private static double[] dailyChange(double[] close, FactorMatrix matrix) {
        double[] change = nanOf(close.length);
        for (int s = 0; s < matrix.segmentCount(); s++) {
            int start = matrix.segmentStart(s);
            int end = matrix.segmentEnd(s);
            for (int t = start + 1; t < end; t++) {
                if (!Double.isNaN(close[t]) && !Double.isNaN(close[t - 1]) && close[t - 1] != 0) {
                    change[t] = close[t] / close[t - 1] - 1;
                }
            }
        }
        return change;
    }

    /** 总体偏度（bias=True）：m3 / m2^1.5（Polars rolling_skew 默认）。 */
    static double skewness(double[] window) {
        int n = window.length;
        double mean = 0;
        for (double v : window) {
            mean += v;
        }
        mean /= n;
        double m2 = 0;
        double m3 = 0;
        for (double v : window) {
            double d = v - mean;
            m2 += d * d;
            m3 += d * d * d;
        }
        m2 /= n;
        m3 /= n;
        if (m2 == 0) {
            return Double.NaN;
        }
        return m3 / Math.pow(m2, 1.5);
    }

    private static double[] nanOf(int length) {
        double[] out = new double[length];
        Arrays.fill(out, Double.NaN);
        return out;
    }

    /** 便捷：物化一批因子的列名清单（依赖展开后的物理列，供诊断/日志）。 */
    public static List<String> requiredPhysicalColumns(Iterable<String> factorIds,
                                                       FactorRegistry registry) {
        List<String> out = new ArrayList<>();
        for (String id : factorIds) {
            out.addAll(registry.dependenciesOf(id));
        }
        return out.stream().distinct().toList();
    }
}
