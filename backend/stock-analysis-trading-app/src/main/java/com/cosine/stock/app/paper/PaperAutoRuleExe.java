package com.cosine.stock.app.paper;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.PaperErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 自动跟单规则域（票05；对偶上游 strategy/paper_auto.py 逐字）：
 *
 * <ul>
 *   <li>规则匹配：strategy → 事件 source=="strategy" 且 strategy_id 相等；
 *       rule → rule_id 相等（:135-138）；</li>
 *   <li>冷却：同规则同 symbol 最近一次自动下单后 N 个<b>日历日</b>内不触发
 *       （按订单 created_at 日期判断，由订单列表重放推导，无独立状态文件，
 *       :141-156）；</li>
 *   <li>仓位：fixed_amount 或 pct_equity × 最近定版 nav（无 nav 用现金，
 *       :159-171）；max_positions 槽位 = 持仓标的 ∪ 挂单买标的（只拦新标的
 *       开仓，:174-184）；</li>
 *   <li>卖出：auto（跟策略）出场 = 全平该标的；固定 sell 按 sizing 且以
 *       {@code 可卖 - 挂单卖} 封顶（:250-263）；</li>
 *   <li>arena 批量建：先整体验证全部规则再落盘（任一非法 400 零写入，
 *       fail-closed）；账户 id 服务端生成 {@code arena_+hex10}，不接受调用方
 *       指定（:426-482）。</li>
 * </ul>
 *
 * <p>偏差（spec）：{@code paper_watch} 合成监控规则与 quote_service 事件
 * 挂线不做——{@link #onRuleEvents} 保留入口（事件形状与上游 rule_events
 * 同构），由后续监控引擎接线；本路径不在 HTTP 面暴露。
 */
@Component
public class PaperAutoRuleExe {

    private static final Logger log = LoggerFactory.getLogger(PaperAutoRuleExe.class);
    private static final Set<String> MATCH_KINDS = Set.of("strategy", "rule");
    private static final Set<String> SIDES = Set.of("buy", "sell", "auto");
    private static final Set<String> SIZE_MODES = Set.of("fixed_amount", "pct_equity");
    private static final Set<String> ORDER_TYPES = Set.of("market", "next_open", "close");
    private static final Set<String> AUTO_BUY_TYPES = Set.of("buy_signal", "pool_entry");

    private final PaperAccountStore store;
    private final PaperOrderExe orderExe;
    private final PaperLedger ledger;

    public PaperAutoRuleExe(PaperAccountStore store, PaperOrderExe orderExe, PaperLedger ledger) {
        this.store = store;
        this.orderExe = orderExe;
        this.ledger = ledger;
    }

    // ── 校验 / 归一（paper_auto.py:45-90 逐字） ──

    public void validateRule(Map<String, Object> rule) {
        if (str(rule.get("name")).trim().isEmpty()) {
            throw reject("规则名称不能为空");
        }
        if (!MATCH_KINDS.contains(str(rule.get("match_kind")))) {
            throw reject("match_kind 非法: " + quote(rule.get("match_kind"))
                    + " (应为 strategy / rule)");
        }
        if (str(rule.get("match_id")).trim().isEmpty()) {
            throw reject("match_id 不能为空");
        }
        if (!SIDES.contains(str(rule.get("side")))) {
            throw reject("side 非法: " + quote(rule.get("side")));
        }
        if ("auto".equals(str(rule.get("side"))) && !"strategy".equals(str(rule.get("match_kind")))) {
            throw reject("side=auto (跟信号方向) 仅支持匹配策略 — 监控规则事件无方向语义");
        }
        if (!SIZE_MODES.contains(str(rule.get("size_mode")))) {
            throw reject("size_mode 非法: " + quote(rule.get("size_mode")));
        }
        Object value = rule.get("size_value");
        if (value instanceof Boolean || !(value instanceof Number n) || n.doubleValue() <= 0) {
            throw reject("size_value 必须是正数");
        }
        if ("pct_equity".equals(str(rule.get("size_mode"))) && n.doubleValue() > 100) {
            throw reject("pct_equity 的 size_value 不能超过 100 (%)");
        }
        if (!ORDER_TYPES.contains(str(rule.get("order_type")))) {
            throw reject("order_type 非法: " + quote(rule.get("order_type")));
        }
        Object cooldown = rule.get("cooldown_days");
        if (cooldown instanceof Boolean || !(cooldown instanceof Number cd)
                || cd.doubleValue() != cd.longValue() || cd.longValue() < 0) {
            throw reject("cooldown_days 必须是非负整数");
        }
        Object maxPositions = rule.get("max_positions");
        if (maxPositions instanceof Boolean || !(maxPositions instanceof Number mp)
                || mp.doubleValue() != mp.longValue() || mp.longValue() < 0) {
            throw reject("max_positions 必须是非负整数 (0 = 不限制)");
        }
    }

    /** 归一（normalize_rule :74-90）：缺省补齐（side 按 match_kind 缺省 auto/buy）。 */
    public Map<String, Object> normalizeRule(Map<String, Object> rule) {
        Map<String, Object> d = new LinkedHashMap<>(rule);
        d.put("name", str(d.get("name")).trim());
        d.put("match_id", str(d.get("match_id")).trim());
        if ("strategy".equals(str(d.get("match_kind")))) {
            d.putIfAbsent("side", "auto");
        } else {
            d.putIfAbsent("side", "buy");
        }
        d.putIfAbsent("size_mode", "fixed_amount");
        d.putIfAbsent("order_type", "next_open");
        d.putIfAbsent("cooldown_days", 5);
        d.putIfAbsent("max_positions", 0);
        d.putIfAbsent("enabled", true);
        d.putIfAbsent("created_at", PaperRules.cnNowIso());
        return d;
    }

    // ── CRUD ──

    public List<Map<String, Object>> listRules(long userId, String accountId, boolean enabledOnly) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> rule : store.listAutoRules(userId, accountId)) {
            Map<String, Object> normalized = normalizeRule(rule);
            if (enabledOnly && !Boolean.TRUE.equals(normalized.get("enabled"))) {
                continue;
            }
            out.add(normalized);
        }
        return out;
    }

    public Map<String, Object> createRule(long userId, String accountId, Map<String, Object> body) {
        Map<String, Object> rule = normalizeRule(new LinkedHashMap<>(body));
        rule.put("id", PaperOrderExe.newId("arule"));
        validateRule(rule);
        store.saveAutoRule(userId, accountId, rule);
        return rule;
    }

    /** 不存在 → null（上游 set_enabled :126-132 同语义；API 层转 404）。 */
    public Map<String, Object> setEnabled(long userId, String accountId, String ruleId, boolean enabled) {
        ReentrantLock lock = store.lockFor(userId, accountId);
        lock.lock();
        try {
            Map<String, Object> rule = store.findAutoRule(userId, accountId, ruleId)
                    .map(this::normalizeRule).orElse(null);
            if (rule == null) {
                return null;
            }
            rule.put("enabled", enabled);
            validateRule(rule);
            store.saveAutoRule(userId, accountId, rule);
            return rule;
        } finally {
            lock.unlock();
        }
    }

    public boolean deleteRule(long userId, String accountId, String ruleId) {
        return store.deleteAutoRule(userId, accountId, ruleId);
    }

    // ── 事件驱动下单（on_rule_events :210-280；HTTP 面不暴露，偏差见类注） ──

    /** 监控事件 → 自动下单。返回本次创建的订单列表（被拒订单只记日志）。 */
    public List<Map<String, Object>> onRuleEvents(long userId, String accountId, List<Map<String, Object>> events) {
        List<Map<String, Object>> created = new ArrayList<>();
        if (events == null || events.isEmpty()) {
            return created;
        }
        List<Map<String, Object>> rules = listRules(userId, accountId, true);
        if (rules.isEmpty()) {
            return created;
        }
        ReentrantLock lock = store.lockFor(userId, accountId);
        lock.lock();
        try {
            for (Map<String, Object> ev : events) {
                String symbol = str(ev.get("symbol")).trim();
                double price = PaperLedger.num(ev.get("price"));
                if (symbol.isEmpty() || price <= 0) {
                    continue;
                }
                for (Map<String, Object> rule : rules) {
                    if (!matches(rule, ev)) {
                        continue;
                    }
                    String side = resolveSide(rule, ev);
                    if (side == null) {
                        continue;
                    }
                    int cooldown = rule.get("cooldown_days") instanceof Number n ? n.intValue() : 0;
                    if (inCooldown(userId, accountId, rule, symbol, cooldown)) {
                        continue;
                    }
                    int qty;
                    if ("buy".equals(side)) {
                        int maxPositions = rule.get("max_positions") instanceof Number n ? n.intValue() : 0;
                        if (maxPositions > 0) {
                            Set<String> used = positionSlotsUsed(userId, accountId);
                            if (used.size() >= maxPositions && !used.contains(symbol)) {
                                log.info("paper auto {}: {} 跳过开仓 — 已达最大持仓 {} ({})",
                                        rule.get("name"), symbol, maxPositions, String.join(", ", used));
                                continue;
                            }
                        }
                        qty = sizingQty(userId, accountId, rule, price);
                    } else {
                        if ("auto".equals(str(rule.get("side")))) {
                            qty = heldQty(userId, accountId, symbol);   // auto 出场 = 全平
                            if (qty <= 0) {
                                continue;
                            }
                        } else {
                            qty = sizingQty(userId, accountId, rule, price);
                            var held = orderExe.sellCapacity(userId, accountId, symbol);
                            if (held == null) {
                                continue;
                            }
                            qty = Math.min(qty, PaperRules.normalizeQty(held.available() - held.pendingSell()));
                        }
                    }
                    if (qty <= 0) {
                        log.info("paper auto {}: {} 金额不足以一手 (价 {})", rule.get("name"), symbol, price);
                        continue;
                    }
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("symbol", symbol);
                    body.put("side", side);
                    body.put("qty", qty);
                    body.put("order_type", str(rule.get("order_type")));
                    body.put("ref_price", price);
                    body.put("source", "auto:" + rule.get("id"));
                    try {
                        created.add(orderExe.createOrder(userId, accountId, body));
                        log.info("paper auto {}: {} 触发 {} {} 股", rule.get("name"), symbol, side, qty);
                    } catch (BizException e) {
                        log.info("paper auto {}: {} 下单被拒: {}", rule.get("name"), symbol, e.getMessage());
                    }
                }
            }
            return created;
        } finally {
            lock.unlock();
        }
    }

    // ── arena 批量建（api/paper.py:426-482；fail-closed 零部分创建） ──

    public Map<String, Object> arenaBatchCreate(long userId, Map<String, Object> body) {
        Object initialCashRaw = body.get("initial_cash");
        if (!(initialCashRaw instanceof Number n) || n.doubleValue() <= 0) {
            throw reject("初始资金必须是正数");
        }
        double initialCash = n.doubleValue();
        if (!(body.get("sources") instanceof List<?> sources)) {
            throw reject("至少需要一个来源");
        }
        if (sources.isEmpty()) {
            throw reject("至少需要一个来源");
        }
        if (sources.size() > 20) {
            throw reject("单次最多创建 20 个对比账户");
        }
        String namePrefix = body.get("name_prefix") == null ? "" : str(body.get("name_prefix")).trim();
        record Prepared(Map<String, Object> rule, String accName) { }
        List<Prepared> prepared = new ArrayList<>();
        for (Object o : sources) {
            if (!(o instanceof Map<?, ?> srcRaw)) {
                throw reject("来源形状非法");
            }
            Map<String, Object> src = castRow(srcRaw);
            String label = str(src.get("name")).trim().isEmpty()
                    ? str(src.get("match_id")).trim() : str(src.get("name")).trim();
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("name", "对比·" + label);
            rule.put("match_kind", src.get("match_kind"));
            rule.put("match_id", str(src.get("match_id")).trim());
            rule.put("side", src.get("side") == null ? "buy" : src.get("side"));
            rule.put("size_mode", src.get("size_mode") == null ? "pct_equity" : src.get("size_mode"));
            rule.put("size_value", src.get("size_value") == null ? 10.0 : src.get("size_value"));
            rule.put("order_type", src.get("order_type") == null ? "next_open" : src.get("order_type"));
            rule.put("cooldown_days", src.get("cooldown_days") == null ? 5 : src.get("cooldown_days"));
            rule.put("max_positions", src.get("max_positions") == null ? 0 : src.get("max_positions"));
            rule.put("enabled", true);
            validateRule(rule);   // 全部通过前不落盘（fail-closed）
            String accName = (namePrefix.isEmpty() ? "" : namePrefix) + label;
            prepared.add(new Prepared(rule, accName));
        }

        List<Map<String, Object>> created = new ArrayList<>();
        for (Prepared p : prepared) {
            String accountId = "arena_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            store.createAccount(userId, accountId, p.accName(), initialCash,
                    numOr(body.get("commission_pct"), PaperRules.DEFAULT_COMMISSION_PCT),
                    numOr(body.get("stamp_tax_pct"), PaperRules.DEFAULT_STAMP_TAX_PCT),
                    numOr(body.get("slippage_bps"), PaperRules.DEFAULT_SLIPPAGE_BPS),
                    Boolean.TRUE.equals(body.get("queue_limit_orders")));
            Map<String, Object> saved = createRule(userId, accountId, p.rule());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("account", accountId);
            row.put("name", p.accName());
            row.put("rule_id", saved.get("id"));
            created.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        return out;
    }

    // ── 内部（:135-207 对偶） ──

    private static boolean matches(Map<String, Object> rule, Map<String, Object> ev) {
        if ("strategy".equals(str(rule.get("match_kind")))) {
            return "strategy".equals(str(ev.get("source"))) && str(ev.get("strategy_id")).equals(str(rule.get("match_id")));
        }
        return str(ev.get("rule_id")).equals(str(rule.get("match_id")));
    }

    private static String resolveSide(Map<String, Object> rule, Map<String, Object> ev) {
        String side = str(rule.get("side"));
        if (!"auto".equals(side)) {
            return side;
        }
        String type = str(ev.get("type"));
        if (AUTO_BUY_TYPES.contains(type)) {
            return "buy";
        }
        if ("sell_signal".equals(type) || "pool_exit".equals(type)) {
            return "sell";
        }
        return null;
    }

    private boolean inCooldown(long userId, String accountId, Map<String, Object> rule,
                               String symbol, int cooldownDays) {
        if (cooldownDays <= 0) {
            return false;
        }
        String prefix = "auto:" + rule.get("id");
        LocalDate today = LocalDate.now(PaperRules.BEIJING);
        for (Map<String, Object> order : store.listOrders(userId, accountId)) {
            if (!prefix.equals(str(order.get("source"))) || !symbol.equals(str(order.get("symbol")))) {
                continue;
            }
            try {
                LocalDate created = LocalDate.parse(str(order.get("created_at")).substring(0, 10));
                if (today.toEpochDay() - created.toEpochDay() < cooldownDays) {
                    return true;
                }
            } catch (RuntimeException e) {
                continue;   // 时间戳缺失/非法的订单不参与冷却（上游 except KeyError/ValueError 同语义）
            }
        }
        return false;
    }

    private int sizingQty(long userId, String accountId, Map<String, Object> rule, double refPrice) {
        if (refPrice <= 0) {
            return 0;
        }
        double amount;
        if ("fixed_amount".equals(str(rule.get("size_mode")))) {
            amount = PaperLedger.num(rule.get("size_value"));
        } else {
            var acc = store.findAccount(userId, accountId).orElse(null);
            if (acc == null) {
                return 0;
            }
            var nav = store.loadNav(userId, accountId);
            double equity = nav.isEmpty() ? PaperLedger.num(acc.get("cash"))
                    : PaperLedger.num(nav.get(nav.size() - 1).get("nav"));
            amount = equity * PaperLedger.num(rule.get("size_value")) / 100.0;
        }
        return PaperRules.qtyFromAmount(amount, refPrice);
    }

    /** 已占槽位：持仓标的 ∪ 挂单买标的（_position_slots_used :174-184）。 */
    private Set<String> positionSlotsUsed(long userId, String accountId) {
        Set<String> used = new HashSet<>();
        store.loadPositions(userId, accountId).ifPresent(doc -> {
            if (doc.get("positions") instanceof Map<?, ?> positions) {
                for (var e : positions.entrySet()) {
                    if (e.getValue() instanceof Map<?, ?> pos && PaperLedger.num(pos.get("qty")) > 0) {
                        used.add(str(e.getKey()));
                    }
                }
            }
        });
        for (Map<String, Object> o : store.listOrders(userId, accountId)) {
            if ("pending".equals(o.get("status")) && "buy".equals(o.get("side"))) {
                used.add(str(o.get("symbol")));
            }
        }
        used.remove("");
        return used;
    }

    private int heldQty(long userId, String accountId, String symbol) {
        return store.loadPositions(userId, accountId)
                .map(doc -> doc.get("positions") instanceof Map<?, ?> p && p.get(symbol) instanceof Map<?, ?> pos
                        ? (int) PaperLedger.num(pos.get("qty")) : 0)
                .orElse(0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castRow(Object row) {
        return (Map<String, Object>) row;
    }

    private static double numOr(Object value, double fallback) {
        return value instanceof Number n ? n.doubleValue() : fallback;
    }

    private static BizException reject(String message) {
        return new BizException(PaperErrors.PARAM_INVALID, message);
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String quote(Object value) {
        return "'" + value + "'";
    }
}
