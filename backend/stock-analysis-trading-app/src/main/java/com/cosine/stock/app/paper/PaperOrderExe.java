package com.cosine.stock.app.paper;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.PaperErrors;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 订单执行（票04；对偶上游 paper.py 订单面 create_order / cancel_order /
 * _fill_order / _queue_or_expire / settle_day）：
 *
 * <ul>
 *   <li><b>建单全闸</b>（:368-465 逐条对偶，错误文案逐字）：账户存在且
 *       active；side/order_type 白名单；qty/amount 恰给其一；qty&gt;0 且百股
 *       整数倍；ETF market 单强制转 next_open（盘中钩子只喂股票）；买现金
 *       预检（参考价上界）；卖 T+1 可卖现算 + 挂单占用；新标的 50 上限；</li>
 *   <li><b>成交定价只用原始价</b>（spec 关键决定 4）：next_open 用 raw_open、
 *       close/market 用 raw_close，先过滑点；涨跌停按前收限幅——买触涨停/
 *       卖触跌停 → queue_limit_orders 开关决定转 next_open 排队（postponed+1，
 *       ≤3）或 expired；资金/可卖二次校验含更早挂单占用（先到先得防穿透）；
 *       现金以台账回放结果定版；</li>
 *   <li><b>结算价印时间闸</b>（_placed_after_price_time :929-947）：当日在
 *       09:30/15:00 之后下单/排队的单当日不成交<b>且不计顺延</b>——无前视
 *       成交；</li>
 *   <li><b>盘后结算幂等</b>（settle_day :950-1028）：缺行情 postponed（&gt;3
 *       过期）；除权仅在 adj_factor 有当日真实 ex_factor 时应用（同 symbol
 *       同日一次）；nav 同日重写；重跑安全；</li>
 *   <li>偏差（spec）：盘中快照即时成交不挂 tick（market 单统一盘后 settle
 *       兜底）；成交告警落 alert 面不做（账本正确性不依赖）。</li>
 * </ul>
 */
@Component
public class PaperOrderExe {

    private static final Logger log = LoggerFactory.getLogger(PaperOrderExe.class);
    private static final Set<String> SIDES = Set.of("buy", "sell");
    private static final Set<String> ORDER_TYPES = Set.of("market", "next_open", "close");

    private final PaperAccountStore store;
    private final PaperLedger ledger;
    private final PaperMarketData market;

    public PaperOrderExe(PaperAccountStore store, PaperLedger ledger, PaperMarketData market) {
        this.store = store;
        this.ledger = ledger;
        this.market = market;
    }

    // ── 建单 ──

    /**
     * 创建订单并校验（create_order :368-465 逐条对偶；错误文案逐字）。
     * qty 与 amount 二选一（amount 按参考价折算百股）；body 键
     * {symbol, side, qty, amount, order_type, ref_price}。
     */
    public Map<String, Object> createOrder(long userId, String accountId, Map<String, Object> body) {
        ReentrantLock lock = store.lockFor(userId, accountId);
        lock.lock();
        try {
            ledger.recover(userId, accountId);
            Optional<Map<String, Object>> accOpt = store.findAccount(userId, accountId);
            Map<String, Object> acc = accOpt
                    .orElseThrow(() -> reject("尚未创建模拟账户"));
            if (!"active".equals(String.valueOf(acc.get("status")))) {
                throw reject("账户已冻结, 拒绝新订单");
            }
            String side = str(body.get("side"));
            String orderType = body.get("order_type") == null ? "market" : str(body.get("order_type"));
            if (!SIDES.contains(side)) {
                throw reject("side 非法: " + quote(side));
            }
            if (!ORDER_TYPES.contains(orderType)) {
                throw reject("order_type 非法: " + quote(orderType));
            }
            String symbol = body.get("symbol") == null ? "" : str(body.get("symbol")).trim();
            if (symbol.isEmpty()) {
                throw reject("symbol 不能为空");
            }
            String assetType = PaperRules.assetTypeOf(symbol);
            if ("market".equals(orderType) && "etf".equals(assetType)) {
                orderType = "next_open";   // ETF 即时单 → 次日开盘（上游 :403-405）
            }
            Number qtyRaw = body.get("qty") instanceof Number n ? n : null;
            Number amountRaw = body.get("amount") instanceof Number n ? n : null;
            Number refRaw = body.get("ref_price") instanceof Number n ? n : null;
            int qty;
            double refPrice = refRaw != null ? refRaw.doubleValue() : 0.0;
            if (qtyRaw == null && amountRaw == null) {
                throw reject("qty 与 amount 必须提供一个");
            }
            if (qtyRaw == null) {
                if (refRaw == null || refRaw.doubleValue() <= 0) {
                    throw reject("amount 模式需要参考价 ref_price");
                }
                qty = PaperRules.qtyFromAmount(amountRaw.doubleValue(), refPrice);
                if (qty <= 0) {
                    throw reject("金额不足以买一手 (参考价 " + fmt(refPrice) + ")");
                }
            } else {
                try {
                    qty = new BigDecimal(qtyRaw.toString()).intValueExact();
                } catch (NumberFormatException | ArithmeticException e) {
                    throw reject("数量必须是正整数");
                }
            }
            if (qty <= 0 || qty % PaperRules.LOT_SIZE != 0) {
                throw reject("数量必须是 " + PaperRules.LOT_SIZE + " 的整数倍");
            }

            double accCash = PaperLedger.num(acc.get("cash"));
            double slippageBps = PaperLedger.num(acc.get("slippage_bps"));
            double commissionPct = PaperLedger.num(acc.get("commission_pct"));
            if ("buy".equals(side)) {
                if (refPrice > 0
                        && qty * refPrice * (1 + slippageBps / 10000)
                        + PaperRules.buyFee(qty, refPrice, commissionPct) > accCash) {
                    throw reject("可用资金不足 (需约 " + String.format("%.0f", qty * refPrice)
                            + ", 可用 " + String.format("%.0f", accCash) + ")");
                }
            } else {
                var capacity = sellCapacity(userId, accountId, symbol);
                if (capacity == null) {
                    throw reject("无 " + symbol + " 持仓, 不能卖出");
                }
                if (qty > capacity.available()) {
                    throw reject("可卖数量不足 (T+1): 可卖 " + capacity.available()
                            + ", 请求数量 " + qty);
                }
                if (capacity.pendingSell() + qty > capacity.available()) {
                    throw reject("可卖数量不足 (T+1): 可卖 " + capacity.available()
                            + ", 已有待成交卖出 " + capacity.pendingSell() + ", 请求数量 " + qty);
                }
            }
            // 持仓标的数上限（仅新开仓的买入；加仓不受限，:438-445）
            var positions = store.loadPositions(userId, accountId)
                    .map(doc -> doc.get("positions") instanceof Map<?, ?> p ? p : Map.of())
                    .orElse(Map.of());
            if ("buy".equals(side) && !positions.containsKey(symbol)) {
                long held = positions.values().stream()
                        .filter(p -> p instanceof Map<?, ?> m && PaperLedger.num(m.get("qty")) > 0)
                        .count();
                if (held >= PaperRules.MAX_POSITION_SYMBOLS) {
                    throw reject("持仓标的数已达上限 " + PaperRules.MAX_POSITION_SYMBOLS
                            + ", 不能再开新仓");
                }
            }

            Map<String, Object> order = new LinkedHashMap<>();
            order.put("id", newId("order"));
            order.put("symbol", symbol);
            order.put("asset_type", assetType);
            order.put("side", side);
            order.put("qty", qty);
            order.put("order_type", orderType);
            order.put("status", "pending");
            order.put("ref_price", refRaw != null ? refPrice : null);
            order.put("postponed", 0);
            String source = body.get("source") == null ? "manual" : str(body.get("source"));
            order.put("source", source);
            order.put("created_at", PaperRules.cnNowIso());
            order.put("filled_at", null);
            order.put("fill_price", null);
            order.put("fees", null);
            order.put("reason", null);
            store.saveOrder(userId, accountId, order);
            return order;
        } finally {
            lock.unlock();
        }
    }

    /** 撤销 pending 订单（cancel_order :468-479；miss/非 pending → 400，上游同语义）。 */
    public Map<String, Object> cancelOrder(long userId, String accountId, String orderId) {
        ReentrantLock lock = store.lockFor(userId, accountId);
        lock.lock();
        try {
            ledger.recover(userId, accountId);
            Map<String, Object> order = store.findOrder(userId, accountId, orderId)
                    .orElseThrow(() -> reject("订单不存在: " + orderId));
            if (!"pending".equals(String.valueOf(order.get("status")))) {
                throw reject("订单状态为 " + order.get("status") + ", 不可撤销");
            }
            order.put("status", "cancelled");
            order.put("reason", "manual cancel");
            store.saveOrder(userId, accountId, order);
            return order;
        } finally {
            lock.unlock();
        }
    }

    // ── 成交 ──

    /**
     * 按指定 raw 价成交一笔订单（_fill_order :645-756 逐条对偶）：滑点 →
     * 涨跌停闸（排队/过期）→ 费用 → 资金/可卖二次校验（含更早挂单占用）→
     * 追加台账 → 订单 filled → 现金按回放定版 → 物化。返回 fill 或 null
     * （null 必伴随订单状态落盘——拒绝必须留痕，上游 :759-763 同语义）。
     */
    public Map<String, Object> fillOrder(long userId, String accountId,
                                         Map<String, Object> acc, Map<String, Object> order,
                                         double rawPrice, String day) {
        ReentrantLock lock = store.lockFor(userId, accountId);
        lock.lock();
        try {
            ledger.recover(userId, accountId);
            Map<String, Object> currentAccount = store.findAccount(userId, accountId)
                    .orElseThrow(() -> reject("尚未创建模拟账户"));
            String orderId = str(order.get("id"));
            Map<String, Object> currentOrder = store.findOrder(userId, accountId, orderId)
                    .orElseThrow(() -> reject("订单不存在: " + orderId));
            if (!"pending".equals(currentOrder.get("status"))) {
                order.putAll(currentOrder);
                return null;
            }
            if (!Double.isFinite(rawPrice) || rawPrice <= 0) {
                throw reject("成交价格必须为有限正数");
            }
            Map<String, Object> fill = fillPendingOrder(userId, accountId, currentAccount, currentOrder,
                    rawPrice, day);
            order.putAll(currentOrder);
            acc.putAll(store.findAccount(userId, accountId).orElseThrow());
            return fill;
        } finally {
            lock.unlock();
        }
    }

    private Map<String, Object> fillPendingOrder(long userId, String accountId,
                                                Map<String, Object> acc, Map<String, Object> order,
                                                double rawPrice, String day) {
        String symbol = str(order.get("symbol"));
        String side = str(order.get("side"));
        int qty = order.get("qty") instanceof Number n ? n.intValue() : 0;
        String assetType = String.valueOf(order.getOrDefault("asset_type", "stock"));
        double slippageBps = PaperLedger.num(acc.get("slippage_bps"));
        double commissionPct = PaperLedger.num(acc.get("commission_pct"));
        double stampTaxPct = PaperLedger.num(acc.get("stamp_tax_pct"));
        double price = PaperRules.applySlippage(rawPrice, side, slippageBps);

        // 涨跌停检查（基于上一交易日 raw close；无上日收盘跳过——新股/数据缺失，:656-665）
        Double prev = market.prevClose(symbol, assetType, LocalDate.parse(day));
        if (prev != null) {
            var limits = PaperRules.limitPrices(prev, symbol, assetType);
            if ("buy".equals(side) && price >= limits.up()) {
                queueOrExpire(userId, accountId, acc, order,
                        "触及涨停 " + limits.up() + " 买不进 (模拟)");
                return null;
            }
            if ("sell".equals(side) && price <= limits.down()) {
                queueOrExpire(userId, accountId, acc, order,
                        "触及跌停 " + limits.down() + " 卖不出 (模拟)");
                return null;
            }
        }

        double fee = "buy".equals(side)
                ? PaperRules.buyFee(qty, price, commissionPct)
                : PaperRules.sellFee(qty, price, commissionPct, stampTaxPct);
        double gross = qty * price;
        double accCash = PaperLedger.num(acc.get("cash"));
        if ("buy".equals(side)) {
            if (gross + fee > accCash + 1e-6) {
                expire(userId, accountId, order,
                        "资金不足 (需 " + String.format("%.2f", gross + fee)
                                + ", 可用 " + String.format("%.2f", accCash) + ")");
                return null;
            }
            // 资金占用兜底：created_at 更早的其他 pending 买入先到先得（:673-685）
            double earlierCash = 0;
            for (Map<String, Object> o : store.listOrders(userId, accountId)) {
                if ("pending".equals(o.get("status")) && "buy".equals(o.get("side"))
                        && !o.get("id").equals(order.get("id"))
                        && orderSortKey(o).compareTo(orderSortKey(order)) < 0) {
                    earlierCash += (o.get("qty") instanceof Number n ? n.intValue() : 0)
                            * (o.get("ref_price") instanceof Number n ? n.doubleValue() : 0);
                }
            }
            if (earlierCash > 0 && gross + fee + earlierCash > accCash + 1e-6) {
                expire(userId, accountId, order,
                        "资金被更早的待成交买入单占用 (约 " + String.format("%.0f", earlierCash)
                                + ", 可用 " + String.format("%.2f", accCash) + ")");
                return null;
            }
        }
        if ("sell".equals(side)) {
            Map<String, Object> pos = store.loadPositions(userId, accountId)
                    .map(doc -> doc.get("positions") instanceof Map<?, ?> p && p.get(symbol) instanceof Map<?, ?> sp
                            ? castRow(sp) : null)
                    .orElse(null);
            int avail = pos != null ? PaperRules.availableOf(pos, day) : 0;
            if (pos == null || PaperLedger.num(pos.get("qty")) < qty || avail < qty) {
                expire(userId, accountId, order, "可卖数量不足 (T+1): 可卖 " + avail);
                return null;
            }
            int pendingSell = 0;
            for (Map<String, Object> o : store.listOrders(userId, accountId)) {
                if ("pending".equals(o.get("status")) && "sell".equals(o.get("side"))
                        && symbol.equals(o.get("symbol"))
                        && !o.get("id").equals(order.get("id"))
                        && orderSortKey(o).compareTo(orderSortKey(order)) < 0) {
                    pendingSell += o.get("qty") instanceof Number n ? n.intValue() : 0;
                }
            }
            if (pendingSell + qty > avail) {
                expire(userId, accountId, order,
                        "可卖数量被更早的待成交卖出单占用: 可卖 " + avail + ", 先到 " + pendingSell);
                return null;
            }
        }

        Map<String, Object> fill = new LinkedHashMap<>();
        fill.put("seq", System.currentTimeMillis());
        fill.put("ts", PaperRules.cnNowIso());
        fill.put("date", day);
        fill.put("order_id", order.get("id"));
        fill.put("symbol", symbol);
        fill.put("asset_type", assetType);
        fill.put("side", side);
        fill.put("qty", qty);
        fill.put("price", price);
        fill.put("fee", fee);
        fill.put("kind", "fill");
        store.appendFill(userId, accountId, fill);

        order.put("status", "filled");
        order.put("filled_at", fill.get("ts"));
        order.put("fill_price", price);
        order.put("fees", fee);
        store.saveOrder(userId, accountId, order);

        // 账本重放并最后推进 projected_fill_bytes；崩溃后 settleDay 会再次恢复。
        ledger.recover(userId, accountId);
        log.info("paper filled: {} {} x {} fee {} (account {})", side, symbol, qty, price, accountId);
        return fill;
    }

    /** 涨跌停拒单处理（_queue_or_expire :766-779）：排队开 → 转 next_open 计顺延；超限/关 → 过期。 */
    public void queueOrExpire(long userId, String accountId, Map<String, Object> acc,
                              Map<String, Object> order, String reason) {
        int postponed = order.get("postponed") instanceof Number n ? n.intValue() : 0;
        if (Boolean.TRUE.equals(acc.get("queue_limit_orders"))) {
            if (postponed < PaperRules.MAX_POSTPONE_DAYS) {
                order.put("order_type", "next_open");
                order.put("postponed", postponed + 1);
                order.put("reason", reason + "; 排队次日重试 (" + (postponed + 1)
                        + "/" + PaperRules.MAX_POSTPONE_DAYS + ")");
                order.put("queued_at", PaperRules.cnNowIso());
                store.saveOrder(userId, accountId, order);
                return;
            }
            reason = reason + "; 排队 " + PaperRules.MAX_POSTPONE_DAYS + " 日未成交, 过期";
        }
        expire(userId, accountId, order, reason);
    }

    /** 拒单置 expired 并立即落盘（_expire :759-763——不允许静默丢弃）。 */
    public void expire(long userId, String accountId, Map<String, Object> order, String reason) {
        order.put("status", "expired");
        order.put("reason", reason);
        store.saveOrder(userId, accountId, order);
    }

    // ── 盘后结算 ──

    /**
     * 盘后结算（settle_day :950-1028 逐条对偶；幂等）：撮合顺延单 → 除权
     * 调整（仅持仓标的，同 symbol 同日一次，无真实 ex_factor 不动）→ 定版
     * 净值（benchmark 仅真实读到才填）。
     */
    public Map<String, Object> settleDay(long userId, String day, String accountId) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("filled", 0);
        summary.put("expired", 0);
        summary.put("corp_actions", 0);
        summary.put("nav", null);
        summary.put("account", accountId);
        ReentrantLock lock = store.lockFor(userId, accountId);
        lock.lock();
        try {
            Optional<Map<String, Object>> accOpt = store.findAccount(userId, accountId);
            if (accOpt.isEmpty()) {
                return summary;
            }
            ledger.recover(userId, accountId);
            Map<String, Object> acc = store.findAccount(userId, accountId).orElseThrow();
            List<Map<String, Object>> pending = new ArrayList<>(store.listOrders(userId, accountId).stream()
                    .filter(o -> "pending".equals(o.get("status"))).toList());
            pending.sort(Comparator.comparing(PaperOrderExe::orderSortKey));
            LocalDate date = LocalDate.parse(day);
            for (Map<String, Object> order : pending) {
                acc = store.findAccount(userId, accountId).orElseThrow();
                String assetType = String.valueOf(order.getOrDefault("asset_type", "stock"));
                var bar = market.dailyBar(str(order.get("symbol")), assetType, date);
                if (bar.isEmpty()) {
                    int postponed = order.get("postponed") instanceof Number n ? n.intValue() : 0;
                    order.put("postponed", postponed + 1);
                    if (postponed + 1 > PaperRules.MAX_POSTPONE_DAYS) {
                        expire(userId, accountId, order,
                                "连续 " + PaperRules.MAX_POSTPONE_DAYS + " 个交易日无行情, 自动过期");
                        bump(summary, "expired");
                    } else {
                        store.saveOrder(userId, accountId, order);
                    }
                    continue;
                }
                if (PaperRules.placedAfterPriceTime(order, day)) {
                    continue;   // 下单/排队时该价已打印，留到下一交易日（不计顺延）
                }
                double raw = "next_open".equals(order.get("order_type")) ? bar.get()[0] : bar.get()[1];
                String before = String.valueOf(order.get("status"));
                if (fillOrder(userId, accountId, acc, order, raw, day) != null) {
                    bump(summary, "filled");
                } else if ("pending".equals(before) && "expired".equals(String.valueOf(order.get("status")))) {
                    bump(summary, "expired");
                }
            }

            // 除权调整（仅持仓标的；同 symbol 同日幂等——重跑不二次乘因子，:989-1018）
            Map<String, Set<String>> applied = new LinkedHashMap<>();
            for (Map<String, Object> f : store.loadFills(userId, accountId)) {
                if ("corp_action".equals(f.get("kind"))) {
                    applied.computeIfAbsent(str(f.get("symbol")), k -> new HashSet<>())
                            .add(str(f.get("date")));
                }
            }
            var positions = ledger.materialize(userId, accountId);
            boolean corpApplied = false;
            for (var entry : positions.entrySet()) {
                Map<String, Object> pos = entry.getValue();
                if (PaperLedger.num(pos.get("qty")) <= 0) {
                    continue;
                }
                String assetType = String.valueOf(pos.getOrDefault("asset_type", "stock"));
                Double factor = market.factorOn(entry.getKey(), assetType, date);
                if (factor == null || factor == 1.0
                        || applied.getOrDefault(entry.getKey(), Set.of()).contains(day)) {
                    continue;
                }
                Map<String, Object> corp = new LinkedHashMap<>();
                corp.put("seq", System.currentTimeMillis());
                corp.put("ts", PaperRules.cnNowIso());
                corp.put("date", day);
                corp.put("order_id", null);
                corp.put("symbol", entry.getKey());
                corp.put("asset_type", assetType);
                corp.put("side", "corp_action");
                corp.put("kind", "corp_action");
                corp.put("factor", factor);
                corp.put("qty_before", pos.get("qty"));
                corp.put("cost_before", pos.get("avg_cost"));
                store.appendFill(userId, accountId, corp);
                corpApplied = true;
                bump(summary, "corp_actions");
            }
            if (corpApplied) {
                ledger.recover(userId, accountId);
            }

            // 定版净值（幂等重写当日行；benchmark 仅真实读到才填，:1020-1027）
            Map<String, Object> nav = ledger.dailyNav(userId, accountId, day, null);
            if (nav != null) {
                Double benchmark = market.indexClose(date);
                if (benchmark != null) {
                    nav.put("benchmark_close", benchmark);
                }
                store.upsertNavLine(userId, accountId, nav);
                summary.put("nav", nav);
            }
            return summary;
        } finally {
            lock.unlock();
        }
    }

    // ── 内部 ──

    /** (T+1 可卖, 同 symbol 已挂 pending 卖出)；无持仓 null（sell_capacity :579-596）。 */
    public record SellCapacity(int available, int pendingSell) { }

    public SellCapacity sellCapacity(long userId, String accountId, String symbol) {
        Map<String, Object> pos = store.loadPositions(userId, accountId)
                .map(doc -> doc.get("positions") instanceof Map<?, ?> p && p.get(symbol) instanceof Map<?, ?> sp
                        ? castRow(sp) : null)
                .orElse(null);
        if (pos == null || PaperLedger.num(pos.get("qty")) <= 0) {
            return null;
        }
        int available = PaperRules.availableOf(pos, PaperRules.cnToday());   // 可卖按当前交易日现算
        int pendingSell = store.listOrders(userId, accountId).stream()
                .filter(o -> "pending".equals(o.get("status")) && "sell".equals(o.get("side"))
                        && symbol.equals(o.get("symbol")))
                .mapToInt(o -> o.get("qty") instanceof Number n ? n.intValue() : 0)
                .sum();
        return new SellCapacity(available, pendingSell);
    }

    /** 撮合顺序键：created_at 先到先得，同刻按 id（_order_sort_key :142-144）。 */
    static String orderSortKey(Map<String, Object> order) {
        return (order.get("created_at") == null ? "" : order.get("created_at"))
                + "|" + (order.get("id") == null ? "" : order.get("id"));
    }

    private static void bump(Map<String, Object> summary, String key) {
        summary.put(key, (summary.get(key) instanceof Number n ? n.intValue() : 0) + 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castRow(Object row) {
        return (Map<String, Object>) row;
    }

    static String newId(String prefix) {
        String ts = LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        return prefix + "_" + ts + "_" + suffix;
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

    private static String fmt(double value) {
        return String.valueOf(value);   // Python f-string 的 float repr 对偶（1500.0 同形）
    }
}
