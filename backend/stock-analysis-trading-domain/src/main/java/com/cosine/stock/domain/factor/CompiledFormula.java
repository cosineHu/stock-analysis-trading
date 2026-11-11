package com.cosine.stock.domain.factor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 因子公式编译产物（票 M4-05，dsl.py {@code CompiledFormula} 逐字段镜像）。
 *
 * @param ok                编译是否通过；false 时 {@link CompiledFormula#expression} 为 null
 * @param errors            结构化错误（E001–E016 族，可编程判别）
 * @param dependencies      展开到基准列的依赖（base 列 + 引用因子依赖展开）
 * @param referencedFactors 引用的注册因子 id（含 virtual，求值前需物化）
 * @param warmupBars        预热行数（引用因子声明与窗口 n+1 取大）
 * @param crossSectional    是否含截面算子（rank/zscore/winsorize）
 * @param formulaText       原公式文本
 * @param expression        求值计划（ok=false 时为 null；返回 null = E013 缺列）
 * @param inputWindows      公式内每个被引用列沿时序算子路径累计的额外窗口根数
 *                          （dsl.py {@code CompiledFormula.input_windows} 对偶）：
 *                          供 {@link FactorSpec#inputWindows} 登记，使派生因子的
 *                          预热沿依赖链累加，见
 *                          {@link FactorRegistry#warmupBarsOf(String)}。
 */
public record CompiledFormula(
        boolean ok,
        List<FactorDslError> errors,
        java.util.Set<String> dependencies,
        java.util.Set<String> referencedFactors,
        int warmupBars,
        boolean crossSectional,
        String formulaText,
        FactorExpression expression,
        Map<String, Integer> inputWindows) {

    /** 兼容构造（未收集窗口的既有调用点 → 空窗口表）。 */
    public CompiledFormula(boolean ok, List<FactorDslError> errors,
                           java.util.Set<String> dependencies, java.util.Set<String> referencedFactors,
                           int warmupBars, boolean crossSectional, String formulaText,
                           FactorExpression expression) {
        this(ok, errors, dependencies, referencedFactors, warmupBars, crossSectional,
                formulaText, expression, Map.of());
    }

    public CompiledFormula {
        inputWindows = inputWindows == null ? Map.of() : Map.copyOf(inputWindows);
    }

    /** TSP api/factors.py {@code _compiled_payload} 兼容形状（validate 响应体）。 */
    public Map<String, Object> toPayload() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", ok);
        body.put("errors", errors.stream().map(FactorDslError::toPayload).toList());
        body.put("dependencies", new TreeSet<>(dependencies).stream().toList());
        body.put("referenced_factors", new TreeSet<>(referencedFactors).stream().toList());
        body.put("warmup_bars", warmupBars);
        body.put("cross_sectional", crossSectional);
        return body;
    }

    /** E013 缺列清单（面板缺少的必需列；空 = 可求值）。 */
    public java.util.Set<String> missingColumns(FactorMatrix matrix) {
        java.util.Set<String> missing = new TreeSet<>();
        for (String column : dependencies) {
            if (!matrix.hasColumn(column)) {
                missing.add(column);
            }
        }
        for (String factor : referencedFactors) {
            if (!matrix.hasColumn(factor)) {
                missing.add(factor);
            }
        }
        return missing;
    }
}
