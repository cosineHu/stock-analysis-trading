package com.cosine.stock.domain.strategy;

import java.util.List;

/**
 * 内置策略契约（票 M2-06）：TSP vendored {@code strategy/builtin/*.py} 的
 * matrix_native 策略（META + MATRIX_STRATEGY）Java 侧对偶。
 *
 * <p>评估契约（与 TSP 对齐）：
 * <ul>
 *   <li><b>输入</b>：单标的 {@link StrategyWindow}（有效 bar 升序，评估点 = 最后一根）
 *       + {@link StrategyParams}（schema 校验后值集完备）；</li>
 *   <li><b>输出</b>：{@link StrategySignal}（entry/exit 双通道布尔；score 预留）；</li>
 *   <li><b>逐日评估</b>：TSP 矩阵在整段历史上逐格产出布尔、screener 取 as_of 行；
 *       本侧等价地以「截至该日的前缀窗口」逐日评估（纯函数，无状态）。</li>
 * </ul>
 * 实现必须为纯函数（无 Spring、无 IO、无可变静态状态）；数据缺失 fail-closed
 * （条件不成立），禁止补零。
 */
public interface BuiltinStrategy {

    /** 策略 id（与 TSP META["id"] 一致，snake_case）。 */
    String id();

    /** 策略名（TSP META["name"]）。 */
    String name();

    /** 策略描述（TSP META["description"]）。 */
    String description();

    /** 参数 schema（TSP META["params"] 对偶；校验见 {@link StrategyParams}）。 */
    List<StrategyParam> paramsSchema();

    /** 在窗口最后一根 bar 上评估（true/false 双通道）。 */
    StrategySignal evaluate(StrategyWindow window, StrategyParams params);
}
