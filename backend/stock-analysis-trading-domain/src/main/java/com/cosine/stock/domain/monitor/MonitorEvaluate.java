package com.cosine.stock.domain.monitor;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/**
 * 监控规则求值核心（票 M3-05）——纯函数：条件树 AND/OR、cooldown 判定、
 * date 提醒窗口、direction 方向门。不知道 HTTP/存储/调度（引擎为 app 层编排）。
 * 语义逐条镜像 TSP app/strategy/monitor.py MonitorRuleEngine（port-trace 同票登记）：
 *
 * <ul>
 *   <li><b>条件树</b>（{@link #conditionsMet}）：op=truth 的布尔信号列经
 *       {@link TruthLookup} 注入求值（checkpoint §二十一：builtin registry /
 *       用户信号库声明式求值；null lookup → 恒 false 旧口径，票03 保存面
 *       runtime_warning 仍声明未知 id）；
 *       字段缺失/NaN≡null → 该条件 false（NaN 参与任何比较恒 false，fail-closed
 *       不补零——TSP polars null 语义同构）；logic=and 全部成立 / or 任一成立；
 *       conditions 为空 → false（保存面已 fail-closed 拒空，防御性兜底）；</li>
 *   <li><b>cooldown</b>（{@link #cooling}）：(now − lastFire) &lt; cooldown 秒 →
 *       冷却中；lastFire 缺失 → 不冷却；cooldown_seconds=0 → 恒不冷却（恒触发）；
 *       存储 = 引擎进程内 Map（重启清空 = 冷却重置，工单声明语义）；</li>
 *   <li><b>date 窗口</b>（{@link #dateInWindow}）：TSP date_rule_in_window 逐字
 *       镜像——[remind_date − lead_days, remind_date] 含今日即命中（自然日窗口，
 *       非交易日不顺延，靠 lead_days 覆盖）；非法输入一律 false（fail-safe）；</li>
 *   <li><b>direction 门</b>（{@link #directionGate}）：price/signal 族语义为
 *       「按当日涨跌方向的过滤」——up=仅当日上涨（change_pct&gt;0）时触发
 *       （向上突破）、down=仅当日下跌（&lt;0）时触发（向下跌破）、
 *       entry/exit/both/未知值 = 不过滤（entry/exit 语义属 strategy 族，
 *       ladder/sector/abnormal 族方向语义在各自票内实现）。change_pct 缺失 →
 *       up/down 门不通过（fail-closed 不误报）。</li>
 *   <li><b>票 M3-06 追加</b>：abnormal 族方向门（{@link #abnormalDirectionAllows}
 *       ——偏离值正负过滤）与 ladder 封单命中（{@link #ladderSealHit}——封单
 *       &gt; 0 且 ≤ threshold 走弱报警），均为 TSP monitor.py 对应分支镜像。</li>
 * </ul>
 */
public final class MonitorEvaluate {

    /** 行快照取数口径：field → double，缺失/不可用返回 NaN（永不补零）。 */
    @FunctionalInterface
    public interface NumberLookup {

        double get(String field);
    }

    /**
     * truth 信号列求值口径（checkpoint §二十一，撤「布尔列未物化」恒 false）：
     * field（signal_/csg_ 前缀）→ 当日布尔。engine 闭包注入（builtin registry /
     * 用户信号库声明式求值）；null lookup = 全部 false（旧口径兼容）。
     */
    @FunctionalInterface
    public interface TruthLookup {

        boolean isTrue(String field);
    }

    private MonitorEvaluate() {
    }

    // ─────────────────────────────────────────────── 条件树（AND/OR）

    /**
     * 条件树求值（TSP _build_condition_mask 行级语义）：任一条件非法/缺失 →
     * 该条件贡献 false（or 语义下可能整体仍由其余条件命中——TSP「字段缺失即空
     * 结果」为全行裁剪，行级逐条件判 false 与其在命中行判定上等价：or 下缺失
     * 条件不拖累其余条件的真实命中）。
     */
    public static boolean conditionsMet(List<Map<String, Object>> conditions, String logic,
                                        NumberLookup row) {
        return conditionsMet(conditions, logic, row, null);
    }

    /** 条件树求值（truth 信号列经 {@link TruthLookup} 注入；null = truth 恒 false 旧口径）。 */
    public static boolean conditionsMet(List<Map<String, Object>> conditions, String logic,
                                        NumberLookup row, TruthLookup truth) {
        if (conditions == null || conditions.isEmpty()) {
            return false;
        }
        boolean or = "or".equalsIgnoreCase(logic == null ? "and" : logic);
        for (Map<String, Object> condition : conditions) {
            boolean hit = conditionMet(condition, row, truth);
            if (or && hit) {
                return true;
            }
            if (!or && !hit) {
                return false;
            }
        }
        return !or;
    }

    /** 单条件求值：truth 经 lookup（null → false）；NaN 缺失 → false；阈值六 op 比较。 */
    static boolean conditionMet(Map<String, Object> condition, NumberLookup row, TruthLookup truth) {
        if (condition == null || row == null) {
            return false;
        }
        String op = text(condition.get("op"));
        if ("truth".equals(op)) {
            // signal_/csg_ 信号列经引擎闭包求值（checkpoint §二十一）；lookup 缺席
            // → false（旧口径兼容；未知信号 id 由 lookup 内 fail-closed 判 false）
            return truth != null && truth.isTrue(text(condition.get("field")));
        }
        double left = row.get(text(condition.get("field")));
        if (Double.isNaN(left)) {
            return false;   // 缺失字段条件判 false（NaN≡null 不补零）
        }
        Double right = number(condition.get("value"));
        if (right == null) {
            return false;
        }
        return switch (op) {
            case ">" -> left > right;
            case ">=" -> left >= right;
            case "<" -> left < right;
            case "<=" -> left <= right;
            case "==" -> left == right;
            case "!=" -> left != right;
            default -> false;   // 未知 op fail-closed（保存面已 400，防御性兜底）
        };
    }

    // ─────────────────────────────────────────────── cooldown 真值

    /**
     * 冷却判定（TSP _last_fire 同语义）：冷却窗口内 → true（跳过）。
     * lastFire=null 首次触发；cooldownSeconds 数值/数字串均可（TSP int() 宽容），
     * 非法/负数按 0 处理（恒不冷却）。
     */
    public static boolean cooling(Long lastFireMs, long nowMs, Object cooldownSeconds) {
        if (lastFireMs == null) {
            return false;
        }
        long cooldown = parseSeconds(cooldownSeconds);
        if (cooldown <= 0) {
            return false;   // cooldown_seconds=0 恒触发
        }
        return nowMs - lastFireMs < cooldown * 1000L;
    }

    /** 数值/数字串 → 秒（TSP int() 宽容镜像）；非法/负数 → 0（恒触发）。 */
    private static long parseSeconds(Object raw) {
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            if (!Double.isFinite(v) || v != Math.rint(v) || v < 0) {
                return 0;
            }
            return (long) v;
        }
        if (raw instanceof String text) {
            try {
                long v = Long.parseLong(text.trim());
                return Math.max(0, v);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    // ─────────────────────────────────────────────── date 提醒窗口

    /** TSP date_rule_in_window 逐字镜像：非法输入一律 false（fail-safe）。 */
    public static boolean dateInWindow(Object remindDate, Object leadDays, LocalDate today) {
        if (today == null) {
            return false;
        }
        LocalDate remind = parseDate(remindDate);
        if (remind == null) {
            return false;
        }
        int lead = parseLeadDays(leadDays);
        if (lead < 0) {
            return false;   // lead 非法（TSP int("x") 抛错 → fail-safe False；null → 0 同 `or 0`）
        }
        return !remind.minusDays(lead).isAfter(today)
                && !remind.isBefore(today);
    }

    /** TSP `int(lead_days or 0)` 镜像：数值/整数字符串可解析；其余 -1（非法标记）。 */
    private static int parseLeadDays(Object raw) {
        if (raw == null) {
            return 0;
        }
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            if (!Double.isFinite(v) || v != Math.rint(v) || v < 0) {
                return -1;
            }
            return (int) v;
        }
        try {
            int v = Integer.parseInt(String.valueOf(raw).trim());
            return v < 0 ? -1 : v;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ─────────────────────────────────────────────── direction 方向门

    /**
     * price/signal 族的 direction 门：up 要求当日上涨（change_pct &gt; 0）、
     * down 要求当日下跌（&lt; 0）、其余值不过滤；change_pct 缺失（NaN）→
     * up/down 一律 false（fail-closed）。返回 true = 允许触发。
     */
    public static boolean directionGate(Object direction, double changePct) {
        String dir = text(direction);
        if ("up".equals(dir)) {
            return !Double.isNaN(changePct) && changePct > 0;
        }
        if ("down".equals(dir)) {
            return !Double.isNaN(changePct) && changePct < 0;
        }
        return true;   // both / entry / exit / 未知：price 族不过滤（strategy 族门在引擎侧）
    }

    /** strategy 族 direction 门：entry 只放行入场侧事件、exit 只放行出场侧、both 全放行。 */
    public static boolean strategyDirectionAllows(Object direction, boolean entrySide) {
        String dir = text(direction);
        return switch (dir) {
            case "entry" -> entrySide;
            case "exit" -> !entrySide;
            default -> true;   // both（缺省语义）
        };
    }

    /**
     * abnormal 族 direction 门（TSP _evaluate_abnormal_rule 镜像）：up 只放行正向
     * 偏离（value &gt; 0）、down 只放行负向（value &lt; 0）、both/未知全放行。
     */
    public static boolean abnormalDirectionAllows(Object direction, double deviationValue) {
        String dir = text(direction);
        if ("up".equals(dir)) {
            return deviationValue > 0;
        }
        if ("down".equals(dir)) {
            return deviationValue < 0;
        }
        return true;
    }

    /**
     * ladder 封单命中判定（TSP _evaluate_ladder 镜像）：封单值 &gt; 0（有数据，
     * 排除无封单源）且 ≤ threshold（封单走弱报警）。缺数据（null/NaN）→ false。
     */
    public static boolean ladderSealHit(Double sealedValue, double threshold) {
        return sealedValue != null && Double.isFinite(sealedValue)
                && sealedValue > 0 && sealedValue <= threshold;
    }

    // ─────────────────────────────────────────────── 辅助

    private static LocalDate parseDate(Object raw) {
        String text = text(raw);
        if (text.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static Double number(Object raw) {
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            return Double.isFinite(v) ? v : null;
        }
        return null;
    }
}
