package com.cosine.stock.domain.signal;

import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyWindow;

/**
 * 声明式信号条件求值器（信号库 csg_ 消费面物化，checkpoint §二十一）：
 * {@link SignalAiDefinition} 白名单校验通过的 {@code Definition} →
 * {@link StrategyWindow} 逐窗口布尔。上游 custom_signals 面板列物化语义的
 * Java 侧对应——信号库定义从此在回测 entry/exit 可消费（builtin 信号同一
 * {@code loadSignals} 管线），不再是「校验通过但求值面缺席」的惰性产物。
 *
 * <p>求值口径（与回测面板逐位一致）：
 * <ul>
 *   <li><b>float32</b>：窗口取值经 {@code F32.cast}（TSP matrix 面板列全为
 *       float32）；数值右值同样 cast 后比较——窗口内两两比较与 Python 逐位一致；</li>
 *   <li><b>fail-closed</b>：任一条件取值缺失（窗口不足 / volume/amount/
 *       turnover_rate 未披露 → NaN，连板越界哨兵 -1）→ 该条件 false——
 *       null 不补零纪律（§12.11）；</li>
 *   <li><b>cross 语义</b>：cross_up = left(t) &gt; right(t) 且
 *       left(t-1) ≤ right(t-1)（上穿），cross_down 镜像；t = 信号日，
 *       leftDays/rightDays 在其上再偏移——需要 barsAgo+1 历史在窗。</li>
 * </ul>
 */
public final class SignalConditionEvaluator {

    private static final String FIELD_PREFIX = "field:";

    private SignalConditionEvaluator() {
    }

    /** 全条件「且」命中；空条件组恒 false（与 parseAndValidate 的非空约束呼应）。 */
    public static boolean matches(SignalAiDefinition.Definition definition, StrategyWindow window) {
        if (definition.conditions().isEmpty() || window.isEmpty()) {
            return false;
        }
        for (SignalAiDefinition.Condition condition : definition.conditions()) {
            if (!matches(condition, window)) {
                return false;
            }
        }
        return true;
    }

    /** 单条件求值（缺值 → false；op 非白名单 → false，校验器前置兜底）。 */
    public static boolean matches(SignalAiDefinition.Condition condition, StrategyWindow window) {
        double left = value(condition.left(), condition.leftDays(), window);
        if (Double.isNaN(left)) {
            return false;
        }
        return switch (condition.op()) {
            case ">", ">=", "<", "<=", "==" -> {
                double right = rightValue(condition, window);
                yield !Double.isNaN(right) && compare(left, condition.op(), right);
            }
            case "cross_up", "cross_down" -> {
                // 前值：leftDays/rightDays 再退一根；窗口不足或任一缺值 → false
                if (!window.has(condition.leftDays() + 1)
                        || (isFieldRef(condition.right()) && !window.has(condition.rightDays() + 1))) {
                    yield false;
                }
                double leftPrev = value(condition.left(), condition.leftDays() + 1, window);
                double right = rightValue(condition, window);
                double rightPrev = isFieldRef(condition.right())
                        ? value(fieldOf(condition.right()), condition.rightDays() + 1, window)
                        : right;
                if (Double.isNaN(leftPrev) || Double.isNaN(right)
                        || Double.isNaN(rightPrev)) {
                    yield false;
                }
                yield "cross_up".equals(condition.op())
                        ? left > right && leftPrev <= rightPrev
                        : left < right && leftPrev >= rightPrev;
            }
            default -> false;
        };
    }

    private static boolean compare(double left, String op, double right) {
        return switch (op) {
            case ">" -> left > right;
            case ">=" -> left >= right;
            case "<" -> left < right;
            case "<=" -> left <= right;
            case "==" -> left == right;
            default -> false;
        };
    }

    /** 右值：数值字符串（F32 cast 与窗口取值同位型）或 field: 引用（带 rightDays 偏移）。 */
    private static double rightValue(SignalAiDefinition.Condition condition, StrategyWindow window) {
        if (isFieldRef(condition.right())) {
            return value(fieldOf(condition.right()), condition.rightDays(), window);
        }
        return F32.cast(Double.parseDouble(condition.right()));
    }

    private static boolean isFieldRef(String right) {
        return right != null && right.startsWith(FIELD_PREFIX);
    }

    private static String fieldOf(String right) {
        return right.substring(FIELD_PREFIX.length());
    }

    /**
     * 白名单字段 → 窗口取值（barsAgo 偏移）。缺值口径：volume/amount/
     * turnover_rate 未披露 → NaN；consecutive_limit_ups 越界哨兵 -1 → NaN
     * （不参与比较）；未知字段 → NaN（白名单校验器前置兜底）。
     */
    private static double value(String field, int barsAgo, StrategyWindow window) {
        if (!window.has(barsAgo)) {
            return Double.NaN;
        }
        return switch (field) {
            case "close" -> window.close(barsAgo);
            case "change_pct" -> window.changePct(barsAgo);
            case "volume" -> window.volume(barsAgo);
            case "amount" -> window.amount(barsAgo);
            case "turnover_rate" -> window.turnoverRate(barsAgo);
            case "consecutive_limit_ups" -> {
                long streak = window.consecutiveLimitUps(barsAgo);
                yield streak < 0 ? Double.NaN : streak;
            }
            default -> Double.NaN;
        };
    }
}
