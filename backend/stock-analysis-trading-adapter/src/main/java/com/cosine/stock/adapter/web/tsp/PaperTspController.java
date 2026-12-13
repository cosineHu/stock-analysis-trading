package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.paper.PaperAccountStore;
import com.cosine.stock.app.paper.PaperAutoRuleExe;
import com.cosine.stock.app.paper.PaperLedger;
import com.cosine.stock.app.paper.PaperMarketData;
import com.cosine.stock.app.paper.PaperOrderExe;
import com.cosine.stock.app.paper.PaperRules;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.PaperErrors;
import com.cosine.stock.domain.market.SnapshotQuote;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 模拟盘（Paper Trading）路由（票06；.scratch/paper/spec.md）——22 条
 * {@code /api/paper/*} 路由 + 执行通道 5 形状具名拒绝，逐条对偶上游
 * api/paper.py（响应键 snake_case 直用字面键，A DR-0009 TSP-mirror 同款）：
 *
 * <ul>
 *   <li><b>用户隔离</b>：上游是单实例全局账本；本仓每请求
 *       {@code users.currentUserId()} 起手，账本根
 *       {@code user_data/paper/{userId}/accounts/{accountId}/}——同一
 *       ?account= 名跨用户互不可见（spec 关键决定 2）；</li>
 *   <li><b>?account=</b> 缺省 "default"，非法形态 400（上游 _acc :28-32 同）；</li>
 *   <li>删除 fail-closed：持仓/挂单非空且 force=false → 400（文案含
 *       "force"，上游 :263-288 同语义，前端按文案分支）；账户 miss 404；</li>
 *   <li>盘中实时估算（/overview、/compare）：快照就绪且为当日、账户 active
 *       时用 lastPrice 估 live_*（estimating=true，软失败降级定版口径）；
 *       快照不可用 → null/false 不造数；</li>
 *   <li>/stats 裸对象返回（上游 :221-223 同，不包 {"stats":…}）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/paper")
public class PaperTspController {

    private final UserContextResolver users;
    private final PaperAccountStore store;
    private final PaperOrderExe orders;
    private final PaperLedger ledger;
    private final PaperAutoRuleExe autoRules;
    private final PaperMarketData market;
    private final SnapshotCache snapshotCache;

    public PaperTspController(UserContextResolver users, PaperAccountStore store,
                              PaperOrderExe orders, PaperLedger ledger,
                              PaperAutoRuleExe autoRules, PaperMarketData market,
                              SnapshotCache snapshotCache) {
        this.users = users;
        this.store = store;
        this.orders = orders;
        this.ledger = ledger;
        this.autoRules = autoRules;
        this.market = market;
        this.snapshotCache = snapshotCache;
    }

    // ── 账户 ──

    @GetMapping("/accounts")
    public Map<String, Object> accounts() {
        long userId = users.currentUserId();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> acc : recoveredAccounts(userId)) {
            String id = str(acc.get("id"));
            List<Map<String, Object>> nav = store.loadNav(userId, id);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            row.put("name", acc.getOrDefault("name", id));
            row.put("status", acc.getOrDefault("status", "active"));
            row.put("initial_cash", acc.get("initial_cash"));
            row.put("cash", acc.get("cash"));
            row.put("latest_nav", nav.isEmpty() ? acc.get("cash") : nav.get(nav.size() - 1).get("nav"));
            row.put("created_at", acc.get("created_at"));
            rows.add(row);
        }
        return Map.of("accounts", rows);
    }

    @GetMapping("/account")
    public Map<String, Object> getAccount(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", store.findAccount(users.currentUserId(), accId).orElse(null));   // Map.of 拒 null
        return out;
    }

    @PostMapping("/account")
    public Map<String, Object> createAccount(@RequestBody Map<String, Object> body,
                                             @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        double initialCash = PaperLedger.num(body.get("initial_cash"));
        if (!(body.get("initial_cash") instanceof Number) || initialCash <= 0) {
            throw reject("初始资金必须是正数");
        }
        String name = body.get("name") instanceof String s && !s.isBlank() ? s.trim() : accId;
        Map<String, Object> acc = store.createAccount(userId, accId, name, initialCash,
                doubleOr(body.get("commission_pct"), PaperRules.DEFAULT_COMMISSION_PCT),
                doubleOr(body.get("stamp_tax_pct"), PaperRules.DEFAULT_STAMP_TAX_PCT),
                doubleOr(body.get("slippage_bps"), PaperRules.DEFAULT_SLIPPAGE_BPS),
                Boolean.TRUE.equals(body.get("queue_limit_orders")));
        return Map.of("account", acc);
    }

    @DeleteMapping("/account")
    public Map<String, Object> deleteAccount(@RequestParam(defaultValue = "false") boolean force,
                                             @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        var accOpt = store.findAccount(userId, accId);
        if (accOpt.isEmpty()) {
            throw new BizException(PaperErrors.ACCOUNT_NOT_FOUND, "账户不存在");
        }
        int holdings = 0;
        var positions = store.loadPositions(userId, accId)
                .map(doc -> doc.get("positions") instanceof Map<?, ?> p ? p : Map.of()).orElse(Map.of());
        for (Object p : positions.values()) {
            if (p instanceof Map<?, ?> m && PaperLedger.num(m.get("qty")) > 0) {
                holdings++;
            }
        }
        int pending = (int) store.listOrders(userId, accId).stream()
                .filter(o -> "pending".equals(o.get("status"))).count();
        if ((holdings > 0 || pending > 0) && !force) {
            List<String> parts = new ArrayList<>();
            if (holdings > 0) {
                parts.add(holdings + " 个持仓标的");
            }
            if (pending > 0) {
                parts.add(pending + " 张待成交订单");
            }
            throw reject("账户仍有 " + String.join(" 与 ", parts) + ", 确认删除需 force=true");
        }
        store.deleteAccount(userId, accId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("deleted", accId);
        out.put("holdings", holdings);
        out.put("pending_orders", pending);
        return out;
    }

    // ── 总览 ──

    @GetMapping("/overview")
    public Map<String, Object> overview(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        var accOpt = store.findAccount(userId, accId);
        if (accOpt.isEmpty()) {
            return new LinkedHashMap<>(Map.of("initialized", false, "account_id", accId));
        }
        Map<String, Object> acc = accOpt.get();
        Map<String, Double> prices = new TreeMap<>(ledger.latestDisplayPrices(userId, accId));
        Map<String, Object> ov = ledger.overview(userId, accId, prices, false);
        Map<String, Double> live = "active".equals(acc.get("status")) ? liveSnapshot() : null;
        if (live != null && hasLivePriceForHolding(ov, live)) {
            prices.putAll(live);
            ov = ledger.overview(userId, accId, prices, true);
        }
        ov.put("fees", feesOf(acc));
        return ov;
    }

    // ── 订单 / 成交 ──

    @PostMapping("/orders")
    public Map<String, Object> createOrder(@RequestBody Map<String, Object> body,
                                           @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        // ref_price 缺省 = 最新分区 raw close（上游 api/paper.py:72-90 _last_close 同语义）
        if (body.get("ref_price") == null && body.get("symbol") != null) {
            String symbol = str(body.get("symbol")).trim();
            if (!symbol.isEmpty()) {
                Double last = market.lastClose(symbol, PaperRules.assetTypeOf(symbol));
                if (last != null) {
                    body = new LinkedHashMap<>(body);
                    body.put("ref_price", last);
                }
            }
        }
        return Map.of("order", orders.createOrder(userId, accId, body));
    }

    @GetMapping("/orders")
    public Map<String, Object> listOrders(@RequestParam(required = false) String status,
                                          @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        var rows = store.listOrders(userId, accId).stream()
                .filter(o -> status == null || status.equals(String.valueOf(o.get("status"))))
                .toList();
        return Map.of("orders", rows);
    }

    @DeleteMapping("/orders/{orderId}")
    public Map<String, Object> cancelOrder(@PathVariable String orderId,
                                           @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        return Map.of("order", orders.cancelOrder(userId, recoverAccount(userId, account), orderId));
    }

    @GetMapping("/trades")
    public Map<String, Object> trades(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        List<Map<String, Object>> fills = new ArrayList<>(store.loadFills(userId, accId));
        fills.sort((a, b) -> Long.compare(
                b.get("seq") instanceof Number n2 ? n2.longValue() : 0,
                a.get("seq") instanceof Number n1 ? n1.longValue() : 0));
        return Map.of("fills", fills);
    }

    @GetMapping("/positions")
    public Map<String, Object> positions(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        var ov = ledger.overview(userId, accId, ledger.latestDisplayPrices(userId, accId), false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("holdings", ov.getOrDefault("holdings", List.of()));
        out.put("initialized", Boolean.TRUE.equals(ov.get("initialized")));
        return out;
    }

    // ── NAV / 统计 / 回合 / 对比 ──

    @GetMapping("/nav")
    public Map<String, Object> nav(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        return Map.of("nav", store.loadNav(userId, recoverAccount(userId, account)));
    }

    /** 裸对象（上游 api/paper.py:221-223 不包 stats 键）。 */
    @GetMapping("/stats")
    public Map<String, Object> stats(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        return ledger.stats(userId, recoverAccount(userId, account));
    }

    @GetMapping("/rounds")
    public Map<String, Object> rounds(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        return Map.of("rounds", PaperLedger.roundTrips(store.loadFills(userId, accId)));
    }

    /** 横向对比全部账户（上游 api/paper.py:232-320；26 键逐一对齐）。 */
    @GetMapping("/compare")
    public Map<String, Object> compare() {
        long userId = users.currentUserId();
        List<Map<String, Object>> accounts = recoveredAccounts(userId);
        List<String> accountIds = accounts.stream().map(a -> str(a.get("id"))).toList();
        Map<String, Double> displayPrices = ledger.latestDisplayPrices(userId, accountIds);
        Map<String, Double> liveSnapshot = liveSnapshot();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> acc : accounts) {
            String accId = str(acc.get("id"));
            var ov = ledger.overview(userId, accId, displayPrices, false);
            if (!Boolean.TRUE.equals(ov.get("initialized"))) {
                continue;   // 空壳目录不进对比
            }
            var st = ledger.stats(userId, accId);
            double initial = PaperLedger.num(acc.get("initial_cash"));
            var navRows = store.loadNav(userId, accId);
            Double dayChangePct = null;
            if (navRows.size() >= 2) {
                double prevNav = PaperLedger.num(navRows.get(navRows.size() - 2).get("nav"));
                double lastNav = PaperLedger.num(navRows.get(navRows.size() - 1).get("nav"));
                if (prevNav > 0) {
                    dayChangePct = PaperRules.round((lastNav / prevNav - 1) * 100, 2);
                }
            }
            var rules = autoRules.listRules(userId, accId, false);
            Double liveTotal = null;
            Double livePnlPct = null;
            if (liveSnapshot != null && "active".equals(acc.get("status"))
                    && hasLivePriceForHolding(ov, liveSnapshot)) {
                Map<String, Double> prices = new TreeMap<>(displayPrices);
                prices.putAll(liveSnapshot);
                var liveOv = ledger.overview(userId, accId, prices, true);
                if (Boolean.TRUE.equals(liveOv.get("initialized"))) {
                    liveTotal = PaperLedger.num(liveOv.get("total"));
                    if (initial > 0) {
                        livePnlPct = PaperRules.round(PaperLedger.num(liveOv.get("total_pnl")) / initial * 100, 2);
                    }
                }
            }
            List<Map<String, Object>> navPairs = new ArrayList<>();
            for (Map<String, Object> n : navRows) {
                Map<String, Object> pair = new LinkedHashMap<>();
                pair.put("date", n.get("date"));
                pair.put("nav", n.get("nav"));
                navPairs.add(pair);
            }
            List<Map<String, Object>> ruleRows = new ArrayList<>();
            int autoEnabled = 0;
            for (Map<String, Object> r : rules) {
                Map<String, Object> rr = new LinkedHashMap<>();
                rr.put("name", r.get("name"));
                rr.put("match_kind", r.get("match_kind"));
                rr.put("match_id", r.get("match_id"));
                rr.put("side", r.get("side"));
                rr.put("enabled", Boolean.TRUE.equals(r.get("enabled")));
                ruleRows.add(rr);
                if (Boolean.TRUE.equals(r.get("enabled"))) {
                    autoEnabled++;
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("live_total", liveTotal);
            row.put("live_pnl_pct", livePnlPct);
            row.put("estimating", liveTotal != null);
            row.put("account", accId);
            row.put("name", acc.get("name") instanceof String s && !s.isEmpty() ? s : accId);
            row.put("status", acc.get("status"));
            row.put("initial_cash", initial);
            row.put("fees", feesOf(acc));
            row.put("total", ov.get("total"));
            row.put("cash", ov.get("cash"));
            row.put("market_value", ov.get("market_value"));
            row.put("total_pnl", ov.get("total_pnl"));
            row.put("pnl_pct", initial > 0
                    ? PaperRules.round(PaperLedger.num(ov.get("total_pnl")) / initial * 100, 2) : null);
            row.put("rounds", st.get("rounds"));
            row.put("win_rate", st.get("win_rate"));
            row.put("profit_loss_ratio", st.get("profit_loss_ratio"));
            row.put("avg_holding_days", st.get("avg_holding_days"));
            row.put("realized_pnl", st.get("realized_pnl"));
            row.put("max_drawdown", st.get("max_drawdown"));
            row.put("nav", navPairs);
            row.put("holdings_count", ((List<?>) ov.getOrDefault("holdings", List.of())).size());
            row.put("created_at", acc.get("created_at"));
            row.put("last_nav_date", navRows.isEmpty() ? null
                    : navRows.get(navRows.size() - 1).get("date"));
            row.put("day_change_pct", dayChangePct);
            row.put("auto_rules", ruleRows);
            row.put("auto_enabled", autoEnabled);
            rows.add(row);
        }
        return Map.of("accounts", rows);
    }

    @PostMapping("/rebuild")
    public Map<String, Object> rebuild(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        if (store.findAccount(userId, accId).isEmpty()) {
            throw reject("尚未创建模拟账户");
        }
        var positions = ledger.rebuild(userId, accId);
        return Map.of("symbols", positions.size());
    }

    // ── 冻结 / 设置 ──

    @PostMapping("/freeze")
    public Map<String, Object> freeze(@RequestParam(defaultValue = "true") boolean frozen,
                                      @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        var accOpt = store.findAccount(userId, accId);
        if (accOpt.isEmpty()) {
            throw reject("尚未创建模拟账户");
        }
        Map<String, Object> acc = accOpt.get();
        acc.put("status", frozen ? "frozen" : "active");
        store.saveAccount(userId, accId, acc);
        return Map.of("account", acc);
    }

    @PostMapping("/settings")
    public Map<String, Object> updateSettings(@RequestBody Map<String, Object> body,
                                              @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        var accOpt = store.findAccount(userId, accId);
        if (accOpt.isEmpty()) {
            throw reject("尚未创建模拟账户");
        }
        Map<String, Object> acc = accOpt.get();
        if (body.get("queue_limit_orders") != null) {
            acc.put("queue_limit_orders", Boolean.TRUE.equals(body.get("queue_limit_orders")));
        }
        for (var range : new Object[][]{
                {"commission_pct", 0.0, 0.01}, {"stamp_tax_pct", 0.0, 0.05}, {"slippage_bps", 0.0, 200.0}}) {
            Object v = body.get((String) range[0]);
            if (v == null) {
                continue;
            }
            double value = v instanceof Number n ? n.doubleValue() : Double.NaN;
            double lo = (double) range[1];
            double hi = (double) range[2];
            if (Double.isNaN(value) || value < lo || value > hi) {
                throw reject(range[0] + " 超出合理范围 (" + lo + "~" + hi + ")");
            }
            acc.put((String) range[0], value);
        }
        store.saveAccount(userId, accId, acc);
        return Map.of("account", acc);
    }

    // ── 自动规则 ──

    @GetMapping("/auto_rules")
    public Map<String, Object> autoRules(@RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        return Map.of("rules", autoRules.listRules(userId, recoverAccount(userId, account), false));
    }

    @PostMapping("/auto_rules")
    public Map<String, Object> createAutoRule(@RequestBody Map<String, Object> body,
                                              @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        if (store.findAccount(userId, accId).isEmpty()) {
            throw reject("尚未创建模拟账户");
        }
        return Map.of("rule", autoRules.createRule(userId, accId, body));
    }

    @PostMapping("/auto_rules/{ruleId}/enabled")
    public Map<String, Object> setAutoRuleEnabled(@PathVariable String ruleId,
                                                  @RequestParam boolean enabled,
                                                  @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        String accId = recoverAccount(userId, account);
        var rule = autoRules.setEnabled(userId, accId, ruleId, enabled);
        if (rule == null) {
            throw new BizException(PaperErrors.RULE_NOT_FOUND, "规则不存在: " + ruleId);
        }
        return Map.of("rule", rule);
    }

    @DeleteMapping("/auto_rules/{ruleId}")
    public Map<String, Object> deleteAutoRule(@PathVariable String ruleId,
                                              @RequestParam(defaultValue = "default") String account) {
        long userId = users.currentUserId();
        if (!autoRules.deleteRule(userId, recoverAccount(userId, account), ruleId)) {
            throw new BizException(PaperErrors.RULE_NOT_FOUND, "规则不存在: " + ruleId);
        }
        return Map.of("ok", true);
    }

    @PostMapping("/arena/batch_create")
    public Map<String, Object> arenaBatchCreate(@RequestBody Map<String, Object> body) {
        return autoRules.arenaBatchCreate(users.currentUserId(), body);
    }

    // ── 内部 ──

    /**
     * 当日实时快照价（raw 口径 lastPrice）：快照为当日（北京）才可用；空 →
     * null（定版口径降级）。上游 get_enriched_today + enriched_date==cn_today
     * 同语义；软失败不抛。
     */
    private Map<String, Double> liveSnapshot() {
        try {
            if (snapshotCache.size() == 0) {
                return null;
            }
            String today = LocalDate.now(PaperRules.BEIJING).toString();
            Map<String, Double> out = null;
            for (SnapshotQuote q : snapshotCache.values()) {
                if (q.lastPrice() == null || !Double.isFinite(q.lastPrice()) || q.lastPrice() <= 0
                        || q.epochMillis() == null) {
                    continue;
                }
                String day = Instant.ofEpochMilli(q.epochMillis())
                        .atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().toString();
                if (!today.equals(day)) {
                    continue;
                }
                if (out == null) {
                    out = new TreeMap<>();
                }
                out.put(q.symbol(), q.lastPrice());
            }
            return out;
        } catch (Exception e) {
            return null;   // 软失败降级定版口径（上游 :150-163 同语义）
        }
    }

    private static boolean hasLivePriceForHolding(Map<String, Object> overview,
                                                  Map<String, Double> livePrices) {
        Object rawHoldings = overview.get("holdings");
        if (!(rawHoldings instanceof List<?> holdings)) {
            return false;
        }
        return holdings.stream().filter(Map.class::isInstance).map(Map.class::cast)
                .map(row -> str(row.get("symbol")))
                .anyMatch(symbol -> livePrices.containsKey(symbol));
    }

    private List<Map<String, Object>> recoveredAccounts(long userId) {
        List<Map<String, Object>> accounts = store.listAccounts(userId);
        List<Map<String, Object>> recovered = new ArrayList<>();
        for (Map<String, Object> account : accounts) {
            String accId = recoverAccount(userId, str(account.get("id")));
            store.findAccount(userId, accId).ifPresent(recovered::add);
        }
        return recovered;
    }

    private String recoverAccount(long userId, String account) {
        String accId = validateAccountId(account);
        ledger.recover(userId, accId);
        return accId;
    }

    private static Map<String, Object> feesOf(Map<String, Object> acc) {
        Map<String, Object> fees = new LinkedHashMap<>();
        fees.put("commission_pct", acc.get("commission_pct"));
        fees.put("stamp_tax_pct", acc.get("stamp_tax_pct"));
        fees.put("slippage_bps", acc.get("slippage_bps"));
        return fees;
    }

    private static String validateAccountId(String account) {
        if (account == null || !PaperAccountStore.ACCOUNT_ID.matcher(account).matches()) {
            throw reject("账户 ID 非法 (仅限字母数字下划线短横线, ≤32 字符): " + account);
        }
        return account;
    }

    private static double doubleOr(Object value, double fallback) {
        return value instanceof Number n ? n.doubleValue() : fallback;
    }

    private static BizException reject(String message) {
        return new BizException(PaperErrors.PARAM_INVALID, message);
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
