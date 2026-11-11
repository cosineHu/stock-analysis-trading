package com.cosine.stock.domain.factor;

import java.util.Map;
import java.util.Set;

/**
 * 因子元数据（票 M4-05，registry.py {@code FactorSpec} 逐字段镜像）。
 *
 * @param id           因子 id（目录顺序 = TSP 历史 FACTOR_COLUMNS 顺序，不得重排）
 * @param label        展示名
 * @param group        分组（动量/趋势/波动率/量价/价格位置/收益形态/流动性/涨停基因/财务/规模/均线偏离/超买超卖）
 * @param formulaText  公式描述（注册表 formula_text，非可执行 DSL）
 * @param kind         base（已物化列）/ virtual（表达式派生）/ composite / custom（动态）
 * @param version      版本（重复注册须提升，fail-closed）
 * @param dependencies 依赖声明（base 为空集合 = 已物化列自身；virtual 展开到基准列）
 * @param warmupBars   评分预热窗口（registry.py 声明值，逐条移植）
 * @param pit          点时标记（财务因子）
 * @param pitSource    点时数据源（financial_announce / share_capital_announce / none）
 * @param assetTypes   适用资产（stock/etf；财务仅 stock）
 * @param scaleFree    跨标的可比（无尺度量纲）
 * @param direction    方向（P1 不预填，以最近检验 IC 符号为准）
 * @param unit         单位（P1 统一 none，未经逐因子核对禁止猜测填充）
 * @param stability    stable / experimental / deprecated
 * @param expression   可执行 DSL 值表达式（virtual 专用；base 为 null；少数无法以
 *                     DSL 精确表达 null 语义的因子为 null，走原生计算器）
 * @param lang         公式语言契约（registry.py:54：「dsl」受限公式 |「python」
 *                     T2 表达式级 Python——本仓未实现 Python 求值，lang=python
 *                     定义在注册/规格转换面 fail-closed 拒绝）
 * @param inputWindows 直接输入及沿公式路径<b>额外</b>需要的根数（registry.py
 *                     {@code input_windows}）：如 {@code ts_sum(close, 5)} 记
 *                     {@code [(close, 5)]}。空集合 = 无额外窗口。仅自定义/python
 *                     定义携带；内置目录因子为依赖展开后的 {@link #dependencies}。
 * @param declaredWarmup 定义方显式声明的预热（registry.py {@code declared_warmup}）；
 *                     仅 python 定义在快照比对中使用，其余为默认 1。
 */
public record FactorSpec(
        String id,
        String label,
        String group,
        String formulaText,
        Kind kind,
        int version,
        Set<String> dependencies,
        int warmupBars,
        boolean pit,
        PitSource pitSource,
        Set<String> assetTypes,
        boolean scaleFree,
        String direction,
        String unit,
        String stability,
        String expression,
        String lang,
        Map<String, Integer> inputWindows,
        int declaredWarmup) {

    /** 兼容构造（未携带 input_windows/declared_warmup 的既有调用点）。 */
    public FactorSpec(String id, String label, String group, String formulaText, Kind kind,
                      int version, Set<String> dependencies, int warmupBars, boolean pit,
                      PitSource pitSource, Set<String> assetTypes, boolean scaleFree,
                      String direction, String unit, String stability, String expression,
                      String lang) {
        this(id, label, group, formulaText, kind, version, dependencies, warmupBars, pit,
                pitSource, assetTypes, scaleFree, direction, unit, stability, expression, lang,
                Map.of(), 1);
    }

    public FactorSpec {
        inputWindows = inputWindows == null ? Map.of() : Map.copyOf(inputWindows);
    }

    /**
     * 直接输入集合（registry.py {@code FactorSpec.inputs}）：有 input_windows 取其键，
     * 否则取组合成员，再否则取展开后的 {@link #dependencies}。
     */
    public Set<String> inputs() {
        if (!inputWindows.isEmpty()) {
            return inputWindows.keySet();
        }
        return dependencies;
    }


    public enum Kind { BASE, VIRTUAL, COMPOSITE, CUSTOM }

    public enum PitSource { NONE, FINANCIAL_ANNOUNCE, SHARE_CAPITAL_ANNOUNCE }

    public static final String LANG_DSL = "dsl";
    public static final String LANG_PYTHON = "python";
    public static final String DIRECTION_NONE = "none";
    public static final String UNIT_NONE = "none";
    public static final String STABILITY_STABLE = "stable";
    public static final Set<String> ALL_ASSETS = Set.of("stock", "etf");
    public static final Set<String> STOCK_ONLY = Set.of("stock");

    /** base 因子便捷构造（依赖为空 = 已物化列自身）。 */
    public static FactorSpec base(String id, String label, String group, String formulaText) {
        return new FactorSpec(id, label, group, formulaText, Kind.BASE, 1, Set.of(), 1,
                false, PitSource.NONE, ALL_ASSETS, true, DIRECTION_NONE, UNIT_NONE,
                STABILITY_STABLE, null, LANG_DSL);
    }

    /** 财务因子便捷构造（pit + 仅股票）。 */
    public static FactorSpec financial(String id, String label, String formulaText) {
        return new FactorSpec(id, label, "财务", formulaText, Kind.BASE, 1, Set.of(), 1,
                true, PitSource.FINANCIAL_ANNOUNCE, STOCK_ONLY, true, DIRECTION_NONE,
                UNIT_NONE, STABILITY_STABLE, null, LANG_DSL);
    }

    /** virtual 因子便捷构造（携带可执行 DSL 表达式；scaleFree 默认 true）。 */
    public static FactorSpec virtual(String id, String label, String group, String formulaText,
                                     Set<String> dependencies, String expression) {
        return new FactorSpec(id, label, group, formulaText, Kind.VIRTUAL, 1, dependencies, 1,
                false, PitSource.NONE, ALL_ASSETS, true, DIRECTION_NONE, UNIT_NONE,
                STABILITY_STABLE, expression, LANG_DSL);
    }

    /** 版本提升副本（动态注册覆盖：同 id 须 version+1，fail-closed 门禁）。 */
    public FactorSpec bumped() {
        return new FactorSpec(id, label, group, formulaText, kind, version + 1, dependencies,
                warmupBars, pit, pitSource, assetTypes, scaleFree, direction, unit,
                stability, expression, lang, inputWindows, declaredWarmup);
    }

    /** TSP column_view() 兼容视图（历史 FACTOR_COLUMNS 条目：键与顺序一致）。 */
    public Map<String, String> columnView() {
        return Map.of("id", id, "label", label, "group", group, "desc", formulaText);
    }

    /** 预热改写副本（滚动窗口虚拟因子声明值，registry.py warmup_bars 逐条移植）。 */
    public FactorSpec withWarmup(int bars) {
        return new FactorSpec(id, label, group, formulaText, kind, version, dependencies,
                bars, pit, pitSource, assetTypes, scaleFree, direction, unit,
                stability, expression, lang, inputWindows, declaredWarmup);
    }

    /** 输入窗口改写副本（自定义定义编译产物 input_windows 登记）。 */
    public FactorSpec withInputWindows(Map<String, Integer> windows, int declared) {
        return new FactorSpec(id, label, group, formulaText, kind, version, dependencies,
                warmupBars, pit, pitSource, assetTypes, scaleFree, direction, unit,
                stability, expression, lang, windows, declared);
    }

    /** 尺度无关改写副本（scale_free=false：跨标的不可比的原值量纲因子）。 */
    public FactorSpec scaleFree(boolean value) {
        return new FactorSpec(id, label, group, formulaText, kind, version, dependencies,
                warmupBars, pit, pitSource, assetTypes, value, direction, unit,
                stability, expression, lang, inputWindows, declaredWarmup);
    }
}
