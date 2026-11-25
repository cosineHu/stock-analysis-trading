package com.cosine.stock.domain.signal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI 生成自定义信号的结构化定义（STRATEGY-501；上游 strategy/custom_signals_ai.py
 * {@code parse_and_validate} 直移）。入参为<b>已解析</b>的 JSON 结构（app 层负责
 * LLM 文本 → JSON 的三级容错提取——domain 生产面保持零序列化依赖），本类做
 * 归一化条件（数值右值字符串化、裸字段名补 field: 前缀、偏移缺省 0）→ 白名单
 * 校验（字段/操作符/偏移界/条数界）。
 *
 * <p>白名单 = 本仓 GET /api/custom-signals/options 面逐字（行情 6 列 + 7 操作符
 * 含 cross_up/cross_down）。只取 name 与 conditions；id/kind 由用户在表单填写，
 * <b>不信任 AI</b>（上游同语义）。通过校验的定义经既有信号库 save 面落盘即编译
 * 生效——「生成后必有验证手段」，不存在跑不起来的产物。
 */
public final class SignalAiDefinition {

    private SignalAiDefinition() {
    }

    /** 行情字段白名单（与 options 面逐字一致）。 */
    public static final Set<String> ALLOWED_FIELDS = Set.of(
            "close", "change_pct", "volume", "amount", "turnover_rate", "consecutive_limit_ups");

    /** 操作符白名单（与 options 面逐字一致）。 */
    public static final Set<String> ALLOWED_OPS = Set.of(
            ">", "<", ">=", "<=", "==", "cross_up", "cross_down");

    /** 日期偏移上限（options 面 maxDays 同源）。 */
    public static final int MAX_DAYS = 60;
    /** 条件数上限（上游 validate 同源）。 */
    public static final int MAX_CONDITIONS = 8;
    /** 名称长度上限。 */
    public static final int MAX_NAME = 30;
    /** 描述长度上限（ai/generate 入参闸）。 */
    public static final int MAX_DESCRIPTION = 500;

    /** 单条条件（右值约定：数字字符串或 {@code field:字段}）。 */
    public record Condition(String left, String op, String right, int leftDays, int rightDays) {
    }

    /** 结构化定义（信号名 + 条件组，多条件「且」关系）。 */
    public record Definition(String name, List<Condition> conditions) {

        public List<Map<String, Object>> conditionsAsMaps() {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Condition c : conditions) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("left", c.left());
                m.put("op", c.op());
                m.put("right", c.right());
                m.put("leftDays", c.leftDays());
                m.put("rightDays", c.rightDays());
                out.add(m);
            }
            return out;
        }
    }

    /**
     * 解析并校验 LLM 返回的 JSON 结构 → {@link Definition}；非法抛
     * {@link IllegalArgumentException}（中文错误，上游 ValueError 同文案族）。
     */
    public static Definition parseAndValidate(Object raw) {
        return parseAndValidate(raw, java.util.Set.of());
    }

    /**
     * 同上（M140 ext 扩展白名单）：{@code extFields} = 扩展时序数值列
     * （{@code ext_{id}_{field}} 合成名，app 层 {@code ExtEvaluationContext}
     * 供应）。扩展列约束（上游 allowed_fields ∪ registry 同口径 + 本站截面
     * 边界）：仅支持<b>当日截面</b>标量比较——leftDays/rightDays 须为 0 且
     * 操作符禁 cross（cross 需窗口历史，扩展截面无历史可回看，允许即恒 false
     * 的静默死条件）。白名单外扩展列照常拒（fail-closed loud）。
     */
    public static Definition parseAndValidate(Object raw, java.util.Set<String> extFields) {
        java.util.Set<String> ext = extFields == null ? java.util.Set.of() : extFields;
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("AI 返回的 JSON 不是对象");
        }
        Object nameRaw = map.get("name");
        if (!(nameRaw instanceof String name) || name.isBlank()) {
            throw new IllegalArgumentException("AI 未返回信号名称 name");
        }
        Object conditionsRaw = map.get("conditions");
        if (!(conditionsRaw instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException("AI 未返回任何条件 conditions");
        }
        if (list.size() > MAX_CONDITIONS) {
            throw new IllegalArgumentException(
                    "条件数超出上限（最多 " + MAX_CONDITIONS + " 个），收到 " + list.size());
        }
        List<Condition> conditions = new ArrayList<>();
        for (Object item : list) {
            conditions.add(normalizeCondition(item, ext));
        }
        validateConditions(conditions, ext);
        return new Definition(name.strip(), List.copyOf(conditions));
    }

    /** 单条件归一化（上游 _normalize_condition 直移）；ext 白名单参与裸名兜底。 */
    private static Condition normalizeCondition(Object item, java.util.Set<String> extFields) {
        if (!(item instanceof Map<?, ?> c)) {
            throw new IllegalArgumentException("条件的每一项必须是 JSON 对象");
        }
        Object leftRaw = c.get("left");
        Object opRaw = c.get("op");
        Object rightRaw = c.get("right");
        if (rightRaw == null) {
            throw new IllegalArgumentException("条件缺少右值 right");
        }
        if (rightRaw instanceof Boolean) {
            throw new IllegalArgumentException("右值不能是布尔值");
        }
        String right;
        if (rightRaw instanceof Number n) {
            right = numToStr(n);
        } else if (rightRaw instanceof String s) {
            right = s.strip();
        } else {
            throw new IllegalArgumentException("右值非法: " + rightRaw);
        }
        if (right.isEmpty()) {
            throw new IllegalArgumentException("右值非法: " + rightRaw);
        }
        // 兜底：AI 偶尔漏写 field: 前缀的裸字段名，补全为规范形式（含扩展列）
        if (!right.startsWith("field:")
                && (ALLOWED_FIELDS.contains(right) || extFields.contains(right))) {
            right = "field:" + right;
        }
        return new Condition(
                leftRaw == null ? "" : String.valueOf(leftRaw).strip(),
                opRaw == null ? "" : String.valueOf(opRaw).strip(),
                right,
                normDays(c.get("leftDays")),
                normDays(c.get("rightDays")));
    }

    /** 白名单校验（上游 custom_signals.validate 安全闸门口径；ext 列带截面约束）。 */
    private static void validateConditions(List<Condition> conditions,
                                           java.util.Set<String> extFields) {
        for (Condition c : conditions) {
            boolean leftExt = extFields.contains(c.left());
            if (!ALLOWED_FIELDS.contains(c.left()) && !leftExt) {
                throw new IllegalArgumentException(
                        "条件字段不在白名单: " + c.left() + "（可用: " + ALLOWED_FIELDS + "）");
            }
            if (!ALLOWED_OPS.contains(c.op())) {
                throw new IllegalArgumentException(
                        "操作符不在白名单: " + c.op() + "（可用: " + ALLOWED_OPS + "）");
            }
            checkRight(c.right(), extFields);
            checkDays(c.leftDays(), "leftDays");
            checkDays(c.rightDays(), "rightDays");
            // 扩展列 = 当日截面值（无窗口历史可回看）：days>0 或 cross 都是恒 false
            // 的静默死条件——保存/读取时 loud 拒绝，不放行
            if (leftExt) {
                if (c.op().startsWith("cross")) {
                    throw new IllegalArgumentException(
                            "扩展列不支持 cross 操作符（扩展数据为当日截面，无窗口历史）: " + c.left());
                }
                if (c.leftDays() > 0) {
                    throw new IllegalArgumentException(
                            "扩展列不支持日期偏移（仅当日截面，leftDays 须为 0）: " + c.left());
                }
            }
            if (c.right().startsWith("field:")
                    && extFields.contains(c.right().substring("field:".length()).strip())
                    && c.rightDays() > 0) {
                throw new IllegalArgumentException(
                        "扩展列不支持日期偏移（仅当日截面，rightDays 须为 0）: "
                                + c.right().substring("field:".length()).strip());
            }
        }
    }

    private static void checkRight(String right, java.util.Set<String> extFields) {
        if (right.startsWith("field:")) {
            String field = right.substring("field:".length()).strip();
            if (!ALLOWED_FIELDS.contains(field) && !extFields.contains(field)) {
                throw new IllegalArgumentException("右值引用字段不在白名单: " + field);
            }
            return;
        }
        try {
            Double.parseDouble(right);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("右值须为数字或 field:字段，收到: " + right);
        }
    }

    private static void checkDays(int days, String name) {
        if (days < 0 || days > MAX_DAYS) {
            throw new IllegalArgumentException(
                    name + " 须在 0-" + MAX_DAYS + " 之间，收到: " + days);
        }
    }

    /** 偏移归一化：缺省 0；数值字符串转 int；无法转换时抛错（validate 报中文错误）。 */
    private static int normDays(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("日期偏移须为整数，收到: " + value);
        }
    }

    private static String numToStr(Number value) {
        double f = value.doubleValue();
        return f == Math.rint(f) ? String.valueOf((long) f) : String.valueOf(f);
    }

}
