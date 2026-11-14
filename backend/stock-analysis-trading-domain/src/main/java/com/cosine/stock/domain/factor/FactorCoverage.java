package com.cosine.stock.domain.factor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 因子覆盖档位推导（票 M4-05）：按 FactorSpec 依赖列在输入列集的可用性判定
 * 「全功能 / 降级点亮」，不硬编码 64/13 名单。
 *
 * <p>规则：因子可用 ⟺ 依赖递归展开到基准列后全部存在于输入列集。降级因子
 * 给出缺失依赖清单（目录降级标注；turnover 系根因 = turnover_rate 未接线、
 * 财务 PIT 根因 = 财务列不在面板——两者同为「数据面缺席，值恒 null」）。
 * 数据面到位（列进入输入集）即自动点亮，无需改代码。
 */
public final class FactorCoverage {

    /**
     * @param spec                因子
     * @param available           是否全功能（依赖列全部可用）
     * @param missingDependencies 缺失的基准依赖列（可用时为空集）
     */
    public record Availability(FactorSpec spec, boolean available, Set<String> missingDependencies) {
    }

    private final List<Availability> entries;

    private FactorCoverage(List<Availability> entries) {
        this.entries = entries;
    }

    /** 以给定输入列集对注册表全部因子做档位推导（目录顺序保持）。 */
    public static FactorCoverage of(FactorRegistry registry, Set<String> availableColumns) {
        List<Availability> entries = new ArrayList<>();
        for (FactorSpec spec : registry.all(null, false)) {
            Set<String> missing = new TreeSet<>();
            for (String dep : registry.dependenciesOf(spec.id())) {
                if (!availableColumns.contains(dep)) {
                    missing.add(dep);
                }
            }
            entries.add(new Availability(spec, missing.isEmpty(), missing));
        }
        return new FactorCoverage(entries);
    }

    /** 全部档位条目（目录顺序）。 */
    public List<Availability> entries() {
        return entries;
    }

    /** 全功能因子 id（目录顺序）。 */
    public List<String> availableIds() {
        return entries.stream().filter(Availability::available)
                .map(e -> e.spec().id()).toList();
    }

    /** 降级因子条目（目录顺序）。 */
    public List<Availability> degraded() {
        return entries.stream().filter(e -> !e.available()).toList();
    }
}
