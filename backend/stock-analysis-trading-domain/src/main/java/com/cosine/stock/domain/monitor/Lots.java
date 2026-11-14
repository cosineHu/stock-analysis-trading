package com.cosine.stock.domain.monitor;

import com.cosine.stock.client.exception.LotErrors;
import com.cosine.stock.domain.market.Thscode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 批次（持仓提醒）领域模型（票 M3-08）——纯函数 normalize / validate /
 * 派生虚拟规则，语义镜像 TSP app/strategy/lots.py validate_lot / normalize_lot /
 * lot_to_rules（port-trace 同票登记）。不知道：HTTP、存储、评估引擎。
 *
 * <p>批次不做会计（TSP issue #230 同口径）：每行一个买入批次，只承载监控点。
 * 提醒联动 = 引擎每轮从 lots 存储读取激活批次 → {@link #priceRule}/{@link #dateRule}
 * 派生<b>虚拟内部规则</b>（id = {@code lot_{id}_p} / {@code lot_{id}_d}）注入既有
 * price/date 求值路径——<b>不落 monitor_rules 表</b>（持仓页与监控中心数据面解耦，
 * 删除批次即撤销，无规则残留），TSP「写派生规则文件 + 重载引擎」的服务端化。
 *
 * <p>校验 fail-closed（工单明示）：qty&gt;0、cost_price&gt;0、target_pct/stop_pct
 * 数值（非负、有限）、symbol 须可归一为 thscode 规范形、日期须 ISO YYYY-MM-DD、
 * lead_days 非负整数、文本/数量护栏。与 TSP 的语义差异（均有据）：
 * <ul>
 *   <li>TSP qty≥0（0 股批次合法）；本票工单为 <b>qty&gt;0</b>；</li>
 *   <li>TSP symbol 仅去空白；本仓 canonical 归一（{@link Thscode#normalize}，
 *       非法 400）——衍生规则的 symbols 面与 enriched bar 键直接对齐；</li>
 *   <li>数值上限护栏（pct ≤ 10000、lead_days ≤ 365、qty/cost ≤ 1e12/1e9）：
 *       票01 note 同款廉价护栏，防病态值放大（TSP 无上限）。</li>
 * </ul>
 *
 * <p>派生规则换算（TSP lot_to_rules 逐条镜像）：目标价 =
 * cost×(1+target_pct/100)、止损价 = cost×(1−stop_pct/100)（pct 为<b>百分数</b>，
 * TSP 前端 Lots.tsx 「{target_pct}%」同语义），阈值 round 4 位小数；条件
 * close≥目标价 / close≤止损价 OR 组合（价格引擎路径）；到期提醒 =
 * remind_date − lead_days 窗口（date 引擎路径，{@link MonitorEvaluate#dateInWindow}）。
 */
public final class Lots {

    /** 单用户批次默认上限（引擎虚拟规则面上界护栏；配置可调）。 */
    public static final int DEFAULT_MAX_LOTS_PER_USER = 50;

    /** 数值护栏上限（target_pct/stop_pct 百分数 ≤ 10000 即 100 倍）。 */
    public static final int MAX_PCT = 10_000;
    public static final int MAX_LEAD_DAYS = 365;
    public static final double MAX_QTY = 1e12;
    public static final double MAX_COST_PRICE = 1e9;

    /** 派生规则 id 前后缀（工单：cooldown 键 ruleId 位 = lot id 的载体）。 */
    public static final String PRICE_RULE_SUFFIX = "_p";
    public static final String DATE_RULE_SUFFIX = "_d";
    /** 派生规则 id 前缀。 */
    public static final String ID_PREFIX = "lot_";

    private Lots() {
    }

    // ─────────────────────────────────────────────── normalize（补缺省，不校验）

    /**
     * 补全缺省字段（TSP normalize_lot 镜像）+ symbol canonical 归一 +
     * 服务端字段剥离（id 由存储层裁决、created_at 以 DB 为准——客户端回显
     * 陈旧值会在列表页冒充真实创建时间，MonitorRuleExe 同语义）。
     */
    public static Map<String, Object> normalize(Map<String, Object> input) {
        Map<String, Object> lot = new LinkedHashMap<>(input == null ? Map.of() : input);
        lot.remove("created_at");
        String symbol = text(lot.get("symbol"));
        // canonical 归一：非法代码原样保留交 validate 归口 400 LOT-003
        //（normalize 不抛——Thscode.normalize 的 IllegalArgumentException 不出此层）
        lot.put("symbol", symbol.isEmpty() || !Thscode.isValid(symbol) ? symbol : Thscode.normalize(symbol));
        lot.put("qty", lot.getOrDefault("qty", 0));
        lot.put("cost_price", lot.getOrDefault("cost_price", 0));
        lot.put("buy_date", blankToNull(lot.get("buy_date")));
        lot.put("target_pct", lot.getOrDefault("target_pct", 0));
        lot.put("stop_pct", lot.getOrDefault("stop_pct", 0));
        lot.put("remind_date", blankToNull(lot.get("remind_date")));
        lot.put("lead_days", lot.getOrDefault("lead_days", 1));
        return lot;
    }

    // ─────────────────────────────────────────────── validate（fail-closed 400）

    /** 校验（TSP validate_lot 同语义，非法即 BizException 400）；调用序 = normalize → validate。 */
    public static void validate(Map<String, Object> lot) {
        if (Thscode.isValid(text(lot.get("symbol"))) == false || text(lot.get("symbol")).isEmpty()) {
            throw LotErrors.symbolInvalid(text(lot.get("symbol")));
        }
        double qty = requireNumber(lot.get("qty"), "数量");
        if (qty <= 0) {
            throw LotErrors.numberInvalid("数量必须是正数");
        }
        if (qty > MAX_QTY) {
            throw LotErrors.numberInvalid("数量超上限 (" + (long) MAX_QTY + ")");
        }
        double cost = requireNumber(lot.get("cost_price"), "成本价");
        if (cost <= 0) {
            throw LotErrors.numberInvalid("成本价必须是正数");
        }
        if (cost > MAX_COST_PRICE) {
            throw LotErrors.numberInvalid("成本价超上限 (" + (long) MAX_COST_PRICE + ")");
        }
        double target = requireNumber(lot.get("target_pct"), "止盈%");
        double stop = requireNumber(lot.get("stop_pct"), "止损%");
        if (target < 0 || stop < 0) {
            throw LotErrors.numberInvalid("止盈% / 止损% 不能为负数");
        }
        if (target > MAX_PCT || stop > MAX_PCT) {
            throw LotErrors.numberInvalid("止盈% / 止损% 超上限 (" + MAX_PCT + ")");
        }
        int lead = requireInteger(lot.get("lead_days"), "提前天数");
        if (lead < 0) {
            throw LotErrors.numberInvalid("提前天数必须是非负整数");
        }
        if (lead > MAX_LEAD_DAYS) {
            throw LotErrors.numberInvalid("提前天数超上限 (" + MAX_LEAD_DAYS + ")");
        }
        LocalDate buyDate = requireDate(lot.get("buy_date"), "买入日期");
        LocalDate remindDate = requireDate(lot.get("remind_date"), "到期日");
        // 至少一个监控点（TSP 同语义：否则 lot 不产生任何提醒，静默无效）
        if (target <= 0 && stop <= 0 && remindDate == null) {
            throw LotErrors.noMonitorPoint();
        }
        if (buyDate != null && remindDate != null && remindDate.isBefore(buyDate)) {
            throw LotErrors.dateInvalid("到期日", String.valueOf(lot.get("remind_date")));
        }
    }

    // ─────────────────────────────────────────────── 派生虚拟规则（纯映射）

    /**
     * 批次 → 到价提醒虚拟规则（TSP lot_to_rules price 分支镜像）：条件 =
     * close≥目标价 / close≤止损价 OR 组合（走引擎 price 求值路径），无监控点
     * 返回 null（引擎侧不产生该批次的到价规则）。lot_id/目标价/止损价随规则
     * 透传（引擎事件组装的 lot 上下文来源）。
     */
    public static Map<String, Object> priceRule(Map<String, Object> lot) {
        String lotId = text(lot.get("id"));
        String symbol = text(lot.get("symbol"));
        double cost = numberOf(lot.get("cost_price"));
        double target = numberOf(lot.get("target_pct"));
        double stop = numberOf(lot.get("stop_pct"));
        double qty = numberOf(lot.get("qty"));
        double targetPrice = round4(cost * (1 + target / 100));
        double stopPrice = round4(cost * (1 - stop / 100));

        List<Map<String, Object>> conditions = new ArrayList<>();
        if (target > 0) {
            conditions.add(condition("close", ">=", targetPrice));
        }
        if (stop > 0) {
            conditions.add(condition("close", "<=", stopPrice));
        }
        if (conditions.isEmpty()) {
            return null;
        }
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("id", ID_PREFIX + lotId + PRICE_RULE_SUFFIX);
        rule.put("name", "批次止盈止损 · " + symbol);
        rule.put("type", "price");
        rule.put("asset_type", "stock");
        rule.put("scope", "symbols");
        rule.put("symbols", List.of(symbol));
        rule.put("conditions", conditions);
        rule.put("logic", "or");
        rule.put("cooldown_seconds", 86_400);
        rule.put("severity", "warn");
        rule.put("enabled", true);
        rule.put("lot_id", lotId);
        rule.put("target_price", target > 0 ? targetPrice : null);
        rule.put("stop_price", stop > 0 ? stopPrice : null);
        // lot 上下文（引擎事件组装「止盈到位/止损预警」消息用；虚拟规则内部键，不落库）
        rule.put("lot_cost", cost);
        rule.put("lot_qty", qty);
        return rule;
    }

    /**
     * 批次 → 到期提醒虚拟规则（TSP lot_to_rules date 分支镜像）：无 remind_date
     * 的批次不产生到期提醒（工单明示）。
     */
    public static Map<String, Object> dateRule(Map<String, Object> lot) {
        String remindDate = text(lot.get("remind_date"));
        if (remindDate.isEmpty()) {
            return null;
        }
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("id", ID_PREFIX + text(lot.get("id")) + DATE_RULE_SUFFIX);
        rule.put("name", "批次到期 · " + text(lot.get("symbol")));
        rule.put("type", "date");
        rule.put("asset_type", "stock");
        rule.put("scope", "symbols");
        rule.put("symbols", List.of(text(lot.get("symbol"))));
        rule.put("remind_date", remindDate);
        rule.put("lead_days", (int) numberOf(lot.get("lead_days")));
        rule.put("cooldown_seconds", 86_400);
        rule.put("severity", "info");
        rule.put("enabled", true);
        rule.put("lot_id", text(lot.get("id")));
        rule.put("lot_qty", numberOf(lot.get("qty")));   // 到期提醒消息的股数上下文
        return rule;
    }

    /** 派生规则 id（托管保护判定用）：lot_{lotId}_p / lot_{lotId}_d。 */
    public static boolean isDerivedRuleId(String ruleId, long lotId) {
        return ruleId != null && (ruleId.equals(ID_PREFIX + lotId + PRICE_RULE_SUFFIX)
                || ruleId.equals(ID_PREFIX + lotId + DATE_RULE_SUFFIX));
    }

    // ─────────────────────────────────────────────── 内部

    private static Map<String, Object> condition(String field, String op, double value) {
        Map<String, Object> condition = new LinkedHashMap<>();
        condition.put("field", field);
        condition.put("op", op);
        condition.put("value", value);
        return condition;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    /** 数值字段 fail-closed 解析：布尔/非数值/NaN/∞ 一律 400（JSON 类型口收口）。 */
    private static double requireNumber(Object raw, String label) {
        if (raw instanceof Boolean || !(raw instanceof Number n)) {
            throw LotErrors.numberInvalid(label + " 必须是数字");
        }
        double v = n.doubleValue();
        if (!Double.isFinite(v)) {
            throw LotErrors.numberInvalid(label + " 必须是有限数字");
        }
        return v;
    }

    /** 整数字段 fail-closed 解析：小数（2.5）一律 400（前票校验矩阵同口径）。 */
    private static int requireInteger(Object raw, String label) {
        double v = requireNumber(raw, label);
        if (v != Math.rint(v)) {
            throw LotErrors.numberInvalid(label + " 必须是整数");
        }
        return (int) v;
    }

    /** 日期字段：null/空白 → null；非 ISO YYYY-MM-DD → 400。 */
    private static LocalDate requireDate(Object raw, String label) {
        String text = text(raw);
        if (text.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (RuntimeException e) {
            throw LotErrors.dateInvalid(label, text);
        }
    }

    private static String text(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    private static Object blankToNull(Object raw) {
        String text = text(raw);
        return text.isEmpty() ? null : text;
    }

    private static double numberOf(Object raw) {
        return raw instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : 0;
    }
}
