package com.cosine.stock.domain.signal;

import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;
import java.util.Map;

/**
 * 入场叠加门（TSP {@code overlay_filter} 覆盖 → 运行链真语义，Stage 2.5 硬过滤）。
 *
 * <p>条件组与自定义信号<b>同形同核</b>（{@link SignalAiDefinition.Condition}），
 * 聚合恒「且」，只 AND 进 entry 通道——exit/score/note 原样透传（上游
 * backtest/strategy.py:1468 同语义）。求值逐条件委托
 * {@link SignalConditionEvaluator#matches(Condition, StrategyWindow)}
 * （float32、cross 前值、缺值 NaN→false 的 fail-closed 口径与 csg_ 共享，
 * 不可能漂移出第二套比较语义）。
 *
 * <p><b>未配置恒等</b>：覆盖键缺席 / 非 List / 空 List → {@link #none()}
 * （上游 _effective_overlay 同语义，engine.py:1229-1234）——
 * {@link #andEntry} 恒返回入参<b>同一实例</b>，运行链字节级零行为变化。
 *
 * <p><b>双层 fail-closed</b>：数据缺值（窗口不足/字段 NaN/连板哨兵）→ 该条件
 * false（不补零、不抛）；配置损坏（字段/操作符/偏移越白名单、超 8 条）→
 * {@code of} 解析时抛 {@link IllegalArgumentException}（loud——静默降级等于
 * 悄悄放宽硬过滤，上游 custom_signals.py:366-369 明文同纪律）。调用方把该异常
 * 映射到各自既有错误面（选股链 → BizException；监控链 → 单规则隔离 catch）。
 *
 * <p><b>窗口供应契约</b>：{@link #minWindowBars()} 为窗口有效 bar 下界
 * （上游 required = overlay_max_days + 1 同义，cross 再 +1——
 * {@code StrategyWindow.has(barsAgo)} 需 barsAgo &lt; size）。现状
 * LOOKBACK_DAYS=120 恒满足；不足时由 has()/NaN 契约自然 fail-closed false。
 *
 * <p><b>扩展列引用（M140）</b>：{@code of(overrides, extFields)} 接受扩展时序
 * 数值列进白名单（当日截面标量比较，cross/days&gt;0 loud 拒）；求值经
 * {@link ExtValues} 值源（app 层按 (symbol, 截面日) 绑定截面快照传入），
 * {@link #extColumns()} 供调用方判定是否需要装载。无引用时传
 * {@link ExtValues#MISSING} 与旧签名逐位同值。
 *
 * <p>命名避让：仓内 "overlay" 另有两义（监控快照覆盖价 / 回测组合归因列），
 * 本类只指策略覆盖档的入场叠加条件。
 */
public final class EntryOverlay {

    /** 未配置单例。 */
    private static final EntryOverlay NONE = new EntryOverlay(null, java.util.Set.of());

    /** 条件组；null = 未配置。 */
    private final SignalAiDefinition.Definition conditions;

    /**
     * 条件组引用的扩展列（M140，{@code ext_} 合成名集合）：调用方据此装载
     * {@link ExtValues} 值源；未配置/纯行情条件 → 空集（不付装载成本）。
     */
    private final java.util.Set<String> extColumns;

    private EntryOverlay(SignalAiDefinition.Definition conditions,
                         java.util.Set<String> extColumns) {
        this.conditions = conditions;
        this.extColumns = extColumns;
    }

    /** 恒等元（未配置）：{@link #andEntry} 恒返回入参同一实例。 */
    public static EntryOverlay none() {
        return NONE;
    }

    /**
     * 覆盖档（{@code StrategyConfigExe.load} 产出的整张 Map）→ 门。
     *
     * <p>取 {@code overlay_filter} 键：缺席 / 非 List / 空 List → {@link #none()}
     * （未配置 = 字节级零行为变化）；非空 List → 包成
     * {@code {"name":"overlay_filter","conditions":[...]}} 走
     * {@link SignalAiDefinition#parseAndValidate(Object)} 同一白名单域
     * （6 字段 / 7 操作符 / 偏移 0-60 / ≤8 条），非法抛
     * {@link IllegalArgumentException}（中文文案同族）。
     */
    public static EntryOverlay of(Map<String, Object> overrides) {
        return of(overrides, java.util.Set.of());
    }

    /**
     * 同上（M140）：{@code extFields} = 本站可评估扩展列（app 层
     * {@code ExtEvaluationContext.availableColumns()} 供应）——overlay 条件从
     * 此可引用扩展时序列（当日截面标量比较；cross/days&gt;0 由校验器 loud 拒）。
     */
    public static EntryOverlay of(Map<String, Object> overrides,
                                  java.util.Set<String> extFields) {
        Object raw = overrides == null ? null : overrides.get("overlay_filter");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return NONE;
        }
        var wrapped = Map.<String, Object>of(
                "name", "overlay_filter",
                "conditions", list);
        SignalAiDefinition.Definition definition =
                SignalAiDefinition.parseAndValidate(wrapped, extFields);
        return new EntryOverlay(definition, referencedExtColumns(definition));
    }

    /** true = 配置了条件组（调用方可整段短路）。 */
    public boolean present() {
        return conditions != null;
    }

    /** 条件组引用的扩展列（空 = 无扩展引用——值源可用 {@link ExtValues#MISSING}）。 */
    public java.util.Set<String> extColumns() {
        return extColumns;
    }

    /**
     * 入场判定直通车（最常用调用方的缝）：
     * {@code signal.hit() && 允许入场} → 原信号<b>同一实例</b>（零分配）；
     * 命中被门否决 → {@code hit=false} 的新信号（exit/score/note 原样——AND 只进
     * entry）；未命中 → 原信号（惰性：不付条件求值成本）。
     *
     * <p>求值次序：未配置 → 未命中 → 逐条件短路（先便宜后贵）。
     */
    public StrategySignal andEntry(StrategyWindow window, StrategySignal signal) {
        return andEntry(window, signal, SignalConditionEvaluator.ExtValues.MISSING);
    }

    /** 同上（扩展列条件经 {@code ext} 值源取当日截面值；无引用时传 MISSING 等价）。 */
    public StrategySignal andEntry(StrategyWindow window, StrategySignal signal,
                                   SignalConditionEvaluator.ExtValues ext) {
        if (conditions == null || !signal.hit()
                || SignalConditionEvaluator.matches(conditions, window, ext)) {
            return signal;
        }
        return new StrategySignal(false, signal.exit(), signal.score(), signal.note());
    }

    /**
     * 低层缝（回测逐日掩码等稀有调用方）：条件组「且」命中该窗口末根 bar。
     * 未配置 → true；空窗口/缺值 → false（kernel 同口径）。
     */
    public boolean allowsEntry(StrategyWindow window) {
        return conditions == null
                || SignalConditionEvaluator.matches(conditions, window,
                        SignalConditionEvaluator.ExtValues.MISSING);
    }

    /** 同上（扩展列经 {@code ext} 值源取当日截面值）。 */
    public boolean allowsEntry(StrategyWindow window,
                               SignalConditionEvaluator.ExtValues ext) {
        return conditions == null || SignalConditionEvaluator.matches(conditions, window, ext);
    }

    /**
     * 窗口有效 bar 下界：逐条件 max(leftDays, rightDays) + (cross ? 2 : 1) 取最大；
     * 未配置 → 0。cross 需 {@code window.has(leftDays+1)}（即 leftDays+2 根），
     * 平条件需 leftDays+1 根。
     */
    public int minWindowBars() {
        if (conditions == null) {
            return 0;
        }
        int min = 1;
        for (SignalAiDefinition.Condition c : conditions.conditions()) {
            int offset = Math.max(c.leftDays(), c.rightDays());
            boolean cross = c.op().startsWith("cross");
            min = Math.max(min, offset + (cross ? 2 : 1));
        }
        return min;
    }

    /**
     * 条件组引用的扩展列（left 直接引用 + right {@code field:} 引用；去重保序）。
     * 扩展列 = 当日截面值，不进 {@link #minWindowBars()}（days 恒 0，无回看需求）。
     *
     * <p>M142 起公开：回测链 csg_ 定义需经同一规则收集 ext 引用列供值源装载
     * （{@code StrategyBacktestService.extLookup} 缝的列清单来源）。
     */
    public static java.util.Set<String> referencedExtColumns(
            SignalAiDefinition.Definition definition) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (SignalAiDefinition.Condition c : definition.conditions()) {
            if (c.left().startsWith("ext_")) {
                out.add(c.left());
            }
            if (c.right().startsWith("field:")
                    && c.right().substring("field:".length()).startsWith("ext_")) {
                out.add(c.right().substring("field:".length()));
            }
        }
        return java.util.Set.copyOf(out);
    }

    /**
     * 内容向量（监控语义签名折叠用，M138）：跨实例稳定的确定性条件组序列化
     * ——每轮重新解析产生新实例，签名折叠必须用内容而非身份。
     * 未配置 → {@code "off"}。
     */
    public String signatureVector() {
        return conditions == null ? "off" : conditions.conditionsAsMaps().toString();
    }

    /**
     * 快照投影（运行快照 params 自述用，M138）：条件组的 Map 形态
     * （{@link SignalAiDefinition.Definition#conditionsAsMaps()}）；
     * 未配置 → null（调用方据此不落键——未配置运行与历史快照保持同形）。
     */
    public List<Map<String, Object>> conditionsAsMaps() {
        return conditions == null ? null : conditions.conditionsAsMaps();
    }
}
