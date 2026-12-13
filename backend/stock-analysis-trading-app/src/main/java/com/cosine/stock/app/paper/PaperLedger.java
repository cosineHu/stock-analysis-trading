package com.cosine.stock.app.paper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * 模拟盘账本核心（票03；对偶上游 strategy/paper.py 台账面）：
 *
 * <ul>
 *   <li><b>append-only fills 是唯一事实源</b>：{@link #replay} 由台账重放推导
 *       （持仓, 现金）——重建与校验的唯一权威实现（paper.py:515-576）；现金从
 *       initial_cash 起算；corp_action 行数量乘 factor、成本除 factor、批次
 *       日期保持原 buy_date（回放天然幂等）；</li>
 *   <li>{@code positions.json} 只是物化缓存（{@link #materialize} 每次成交后
 *       重写，available_qty 按「今天」口径落盘——判定一律 {@link
 *       PaperRules#availableOf} 现算，跨日不失效，上游 sell_capacity :579-596
 *       注释同义）；</li>
 *   <li>回合统计 FIFO 配对（:1139-1174，入场价含买入费、出场净额扣卖出费）；
 *       stats 全 null 面（无亏损盈亏比 null / 无净值 max_drawdown null）
 *       不补零；</li>
 *   <li>NAV 缺行情按成本计（保守 + 告警，:1044-1065）；benchmark_close 仅在
 *       kline_index_daily 真读到 000300.SH 时填，否则 null。</li>
 * </ul>
 */
@Component
public class PaperLedger {

    private static final Logger log = LoggerFactory.getLogger(PaperLedger.class);

    private final PaperAccountStore store;
    private final PaperMarketData market;

    public PaperLedger(PaperAccountStore store, PaperMarketData market) {
        this.store = store;
        this.market = market;
    }

    /** replay 结果：positions（symbol → 持仓）+ 权威现金。 */
    public record Replay(Map<String, Map<String, Object>> positions, double cash) { }

    // ── 回放（唯一权威） ──

    /** 台账重放 → (positions, cash)（paper.py:515-576 逐行对偶；fills 为空读盘）。 */
    public Replay replay(long userId, String accountId, List<Map<String, Object>> fills) {
        double cash = store.findAccount(userId, accountId)
                .map(a -> a.get("initial_cash") instanceof Number n ? n.doubleValue() : 0.0)
                .orElse(0.0);
        Map<String, Map<String, Object>> positions = new LinkedHashMap<>();
        if (fills == null) {
            fills = store.loadFills(userId, accountId);
        }
        for (Map<String, Object> f : fills) {
            String kind = String.valueOf(f.getOrDefault("kind", "fill"));
            String symbol = String.valueOf(f.get("symbol"));
            if ("corp_action".equals(kind)) {
                Map<String, Object> pos = positions.get(symbol);
                if (pos == null) {
                    continue;
                }
                double factor = f.get("factor") instanceof Number n ? n.doubleValue() : 0.0;
                applyCorpAction(pos, factor);
                continue;
            }
            String side = String.valueOf(f.get("side"));
            int qty = f.get("qty") instanceof Number n ? n.intValue() : 0;
            double price = f.get("price") instanceof Number n ? n.doubleValue() : 0.0;
            double fee = f.get("fee") instanceof Number n ? n.doubleValue() : 0.0;
            Map<String, Object> pos = positions.get(symbol);
            if ("buy".equals(side)) {
                cash -= qty * price + fee;
                if (pos == null) {
                    pos = emptyPosition(f);
                    positions.put(symbol, pos);
                }
                double avg = num(pos.get("avg_cost"));
                double held = num(pos.get("qty"));
                double totalCost = avg * held + qty * price + fee;
                pos.put("qty", held + qty);
                pos.put("avg_cost", PaperRules.round(totalCost / (held + qty), 6));
                ((List<Object>) lotList(pos)).add(newLot(String.valueOf(f.get("date")), qty));
            } else {
                cash += qty * price - fee;
                if (pos == null) {
                    log.warn("paper replay: sell without position {} (台账异常)", symbol);
                    pos = emptyPosition(f);
                    positions.put(symbol, pos);
                }
                double remain = qty;   // corp_action 后批次可为小数——remain 用 double（上游同口径）
                for (Object o : lotList(pos)) {
                    if (!(o instanceof Map<?, ?> rawLot)) {
                        continue;
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> lot = (Map<String, Object>) rawLot;
                    if (remain <= 0) {
                        break;
                    }
                    double lotQty = num(lot.get("qty"));
                    double take = Math.min(lotQty, remain);
                    lot.put("qty", lotQty - take);
                    remain -= take;
                }
                ((List<Object>) lotList(pos)).removeIf(l -> l instanceof Map<?, ?> m && num(m.get("qty")) <= 1e-9);
                double newQty = Math.max(0, num(pos.get("qty")) - qty);
                pos.put("qty", newQty);
                if (newQty == 0) {
                    pos.put("avg_cost", 0.0);
                }
            }
            pos.put("available_qty", PaperRules.availableOf(pos, null));
        }
        return new Replay(positions, PaperRules.round(cash, 2));
    }

    /** 物化缓存重建（_materialize :612-623）：available_qty 按「今天」口径写回。 */
    public Map<String, Map<String, Object>> materialize(long userId, String accountId) {
        Replay replay = replay(userId, accountId, null);
        String today = PaperRules.cnToday();
        for (Map<String, Object> pos : replay.positions().values()) {
            pos.put("available_qty", PaperRules.availableOf(pos, today));
        }
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("updated_at", PaperRules.cnNowIso());
        document.put("positions", replay.positions());
        store.savePositions(userId, accountId, document);
        return replay.positions();
    }

    /**
     * 崩溃恢复：严格重读完整 fills，先修订单/现金/持仓，再最后推进字节检查点。
     * 完整坏行、已损坏订单或落盘失败均不推进检查点，下次仍可重试。
     */
    public boolean recover(long userId, String accountId) {
        var lock = store.lockFor(userId, accountId);
        lock.lock();
        try {
            var accountOpt = store.findAccount(userId, accountId);
            if (accountOpt.isEmpty()) {
                return false;
            }
            Map<String, Object> account = accountOpt.get();
            Object rawCheckpoint = account.get("projected_fill_bytes");
            long checkpoint;
            if (rawCheckpoint == null) {
                checkpoint = 0L;   // legacy account; strict snapshot validates and reconciles it
            } else if (rawCheckpoint instanceof Number n
                    && Double.isFinite(n.doubleValue()) && n.longValue() >= 0
                    && n.doubleValue() == n.longValue()) {
                checkpoint = n.longValue();
            } else {
                throw new IllegalStateException("模拟盘成交检查点无效，拒绝恢复");
            }
            PaperAccountStore.FillSnapshot snapshot = store.loadFillsForRecovery(userId, accountId);
            validateRecoveryFills(snapshot.fills());
            boolean recoveryEvidence = store.hasRecoveryEvidence(userId, accountId, account);
            if (snapshot.fills().isEmpty() && recoveryEvidence) {
                throw new IllegalStateException("账户存在历史持仓证据但成交账本为空，拒绝恢复");
            }
            if (snapshot.fills().isEmpty() && checkpoint == 0L) {
                return false;
            }
            // 先校验全部本地订单与成交，避免后面的冲突使前序订单已被部分修复。
            for (Map<String, Object> fill : snapshot.fills()) {
                if (!"fill".equals(String.valueOf(fill.getOrDefault("kind", "fill")))) {
                    continue;
                }
                String orderId = String.valueOf(fill.getOrDefault("order_id", ""));
                if (orderId.isBlank() || !store.orderFileExists(userId, accountId, orderId)) {
                    continue;
                }
                Map<String, Object> order = store.findOrder(userId, accountId, orderId)
                        .orElseThrow(() -> new IllegalStateException(
                                "成交对应订单文件损坏，拒绝推进检查点: " + orderId));
                validateOrderMatchesFill(order, fill, orderId);
            }
            boolean changed = checkpoint != snapshot.completeBytes()
                    || store.loadPositions(userId, accountId).isEmpty();
            for (Map<String, Object> fill : snapshot.fills()) {
                if (!"fill".equals(String.valueOf(fill.getOrDefault("kind", "fill")))) {
                    continue;
                }
                String orderId = String.valueOf(fill.getOrDefault("order_id", ""));
                if (orderId.isBlank() || !store.orderFileExists(userId, accountId, orderId)) {
                    continue;   // legacy/imported fill without a local order document
                }
                Map<String, Object> order = store.findOrder(userId, accountId, orderId)
                        .orElseThrow(() -> new IllegalStateException(
                                "成交对应订单文件损坏，拒绝推进检查点: " + orderId));
                if (!"filled".equals(order.get("status"))
                        || !sameNumber(order.get("fill_price"), fill.get("price"))
                        || !sameNumber(order.get("fees"), fill.get("fee"))
                        || !String.valueOf(order.get("filled_at")).equals(String.valueOf(fill.get("ts")))) {
                    changed = true;
                    order.put("status", "filled");
                    order.put("filled_at", fill.get("ts"));
                    order.put("fill_price", fill.get("price"));
                    order.put("fees", fill.get("fee"));
                    store.saveOrder(userId, accountId, order);
                }
            }
            Replay replay = replay(userId, accountId, snapshot.fills());
            if (!Double.isFinite(replay.cash()) || replay.cash() < -1e-6
                    || replay.positions().values().stream().anyMatch(position ->
                    !Double.isFinite(num(position.get("qty"))) || num(position.get("qty")) < -1e-9)) {
                throw new IllegalStateException("模拟盘重放违反现金/持仓约束，拒绝恢复");
            }
            if (!sameNumber(account.get("cash"), replay.cash())
                    || !samePositionProjection(store.loadPositions(userId, accountId), replay.positions())) {
                changed = true;
            }
            if (!changed) {
                return false;
            }
            account.put("cash", replay.cash());
            store.saveAccount(userId, accountId, account);
            materialize(userId, accountId);
            account.put("projected_fill_bytes", snapshot.completeBytes());
            store.saveAccount(userId, accountId, account);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 修复兜底：账户锁覆盖恢复、重放和物化全过程。 */
    public Map<String, Map<String, Object>> rebuild(long userId, String accountId) {
        var lock = store.lockFor(userId, accountId);
        lock.lock();
        try {
            recover(userId, accountId);
            Replay replay = replay(userId, accountId, null);
            store.findAccount(userId, accountId).ifPresent(acc -> {
                acc.put("cash", replay.cash());
                store.saveAccount(userId, accountId, acc);
            });
            return materialize(userId, accountId);
        } finally {
            lock.unlock();
        }
    }

    private static boolean sameLots(Object left, Object right) {
        if (!(left instanceof List<?> actual) || !(right instanceof List<?> expected)
                || actual.size() != expected.size()) {
            return false;
        }
        for (int i = 0; i < actual.size(); i++) {
            if (!(actual.get(i) instanceof Map<?, ?> actualLot)
                    || !(expected.get(i) instanceof Map<?, ?> expectedLot)
                    || !String.valueOf(actualLot.get("date")).equals(String.valueOf(expectedLot.get("date")))
                    || !sameNumber(actualLot.get("qty"), expectedLot.get("qty"))) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameNumber(Object left, Object right) {
        return left instanceof Number a && right instanceof Number b
                && Double.isFinite(a.doubleValue()) && Double.isFinite(b.doubleValue())
                && Math.abs(a.doubleValue() - b.doubleValue()) < 1e-9;
    }

    private static boolean samePositionProjection(
            java.util.Optional<Map<String, Object>> document,
            Map<String, Map<String, Object>> expected) {
        if (document.isEmpty() || !(document.get().get("positions") instanceof Map<?, ?> actual)
                || actual.size() != expected.size()) {
            return false;
        }
        for (var entry : expected.entrySet()) {
            if (!(actual.get(entry.getKey()) instanceof Map<?, ?> pos)
                    || !sameNumber(pos.get("qty"), entry.getValue().get("qty"))
                    || !sameNumber(pos.get("avg_cost"), entry.getValue().get("avg_cost"))
                    || !String.valueOf(pos.get("asset_type")).equals(
                    String.valueOf(entry.getValue().get("asset_type")))
                    || !sameLots(pos.get("lots"), entry.getValue().get("lots"))) {
                return false;
            }
        }
        return true;
    }

    private static void validateOrderMatchesFill(Map<String, Object> order, Map<String, Object> fill,
                                                 String orderId) {
        boolean matches = Objects.equals(String.valueOf(order.get("symbol")), String.valueOf(fill.get("symbol")))
                && Objects.equals(String.valueOf(order.get("side")), String.valueOf(fill.get("side")))
                && order.get("asset_type") != null && fill.get("asset_type") != null
                && Objects.equals(String.valueOf(order.get("asset_type")),
                String.valueOf(fill.get("asset_type")))
                && sameNumber(order.get("qty"), fill.get("qty"));
        if (!matches) {
            throw new IllegalStateException("模拟盘成交与订单信息不一致，拒绝推进检查点: " + orderId);
        }
    }

    private static void validateRecoveryFills(List<Map<String, Object>> fills) {
        Set<String> filledOrders = new LinkedHashSet<>();
        Map<String, Double> quantities = new LinkedHashMap<>();
        for (Map<String, Object> fill : fills) {
            String kind = String.valueOf(fill.getOrDefault("kind", "fill"));
            String symbol = String.valueOf(fill.get("symbol"));
            if (symbol.isBlank() || !(fill.get("seq") instanceof Number)) {
                throw new IllegalStateException("模拟盘成交账本字段无效，拒绝恢复");
            }
            if ("corp_action".equals(kind)) {
                double factor = num(fill.get("factor"));
                try {
                    LocalDate.parse(String.valueOf(fill.get("date")));
                } catch (DateTimeParseException e) {
                    throw new IllegalStateException("模拟盘除权日期无效，拒绝恢复", e);
                }
                if (!Double.isFinite(factor) || factor <= 0 || !quantities.containsKey(symbol)
                        || !Double.isFinite(quantities.get(symbol) * factor)) {
                    throw new IllegalStateException("模拟盘除权记录无效，拒绝恢复");
                }
                quantities.computeIfPresent(symbol, (ignored, qty) -> qty * factor);
                continue;
            }
            String side = String.valueOf(fill.get("side"));
            String orderId = String.valueOf(fill.get("order_id"));
            String date = String.valueOf(fill.get("date"));
            int qty = fill.get("qty") instanceof Number n ? n.intValue() : 0;
            double rawQty = num(fill.get("qty"));
            double price = num(fill.get("price"));
            double fee = num(fill.get("fee"));
            if (!"fill".equals(kind) || !("buy".equals(side) || "sell".equals(side))
                    || orderId.isBlank() || !filledOrders.add(orderId) || qty <= 0
                    || rawQty != qty || qty % PaperRules.LOT_SIZE != 0
                    || !Double.isFinite(price) || price <= 0 || !Double.isFinite(fee) || fee < 0) {
                throw new IllegalStateException("模拟盘成交记录无效或重复，拒绝恢复");
            }
            try {
                LocalDate.parse(date);
            } catch (DateTimeParseException e) {
                throw new IllegalStateException("模拟盘成交日期无效，拒绝恢复", e);
            }
            double held = quantities.getOrDefault(symbol, 0.0);
            if ("sell".equals(side) && qty > held + 1e-9) {
                throw new IllegalStateException("模拟盘卖出成交超过台账持仓，拒绝恢复");
            }
            quantities.put(symbol, held + ("buy".equals(side) ? qty : -qty));
        }
    }

    // ── 回合统计（FIFO 配对，:1139-1174） ──

    /** FIFO 开→平回合：入场价含买入费、出场净额扣卖出费。 */
    public static List<Map<String, Object>> roundTrips(List<Map<String, Object>> fills) {
        Map<String, List<Map<String, Object>>> lots = new LinkedHashMap<>();
        List<Map<String, Object>> rounds = new ArrayList<>();
        for (Map<String, Object> f : fills) {
            if (!"fill".equals(String.valueOf(f.getOrDefault("kind", "fill")))) {
                continue;
            }
            String symbol = String.valueOf(f.get("symbol"));
            String side = String.valueOf(f.get("side"));
            int qty = f.get("qty") instanceof Number n ? n.intValue() : 0;
            double price = f.get("price") instanceof Number n ? n.doubleValue() : 0.0;
            double fee = f.get("fee") instanceof Number n ? n.doubleValue() : 0.0;
            if ("buy".equals(side)) {
                Map<String, Object> lot = new LinkedHashMap<>();
                lot.put("date", String.valueOf(f.get("date")));
                lot.put("qty", qty);
                lot.put("cost", price * qty + fee);
                lots.computeIfAbsent(symbol, k -> new ArrayList<>()).add(lot);
                continue;
            }
            int remain = qty;
            double proceedsUnit = price - fee / Math.max(qty, 1);
            List<Map<String, Object>> pool = lots.getOrDefault(symbol, new ArrayList<>());
            while (remain > 0 && !pool.isEmpty()) {
                Map<String, Object> lot = pool.get(0);
                int lotQty = lot.get("qty") instanceof Number n ? n.intValue() : 0;
                double lotCost = lot.get("cost") instanceof Number n ? n.doubleValue() : 0.0;
                int take = Math.min(lotQty, remain);
                double costPart = lotCost * take / lotQty;
                double pnl = proceedsUnit * take - costPart;
                String openDate = String.valueOf(lot.get("date"));
                String closeDate = String.valueOf(f.get("date"));
                Map<String, Object> round = new LinkedHashMap<>();
                round.put("symbol", symbol);
                round.put("open_date", openDate);
                round.put("close_date", closeDate);
                round.put("qty", take);
                round.put("pnl", PaperRules.round(pnl, 2));
                round.put("pnl_pct", costPart != 0 ? PaperRules.round(pnl / costPart * 100, 2) : 0.0);
                round.put("holding_days", daysBetween(openDate, closeDate));
                rounds.add(round);
                lot.put("qty", lotQty - take);
                lot.put("cost", lotCost - costPart);
                if (lotQty - take <= 0) {
                    pool.remove(0);
                }
                remain -= take;
            }
        }
        return rounds;
    }

    /** 最大回撤（0~1 小数；空序列 null、单点 0；v≤0 跳过，:1177-1187）。 */
    public static Double maxDrawdown(List<Double> navValues) {
        Double peak = null;
        Double mdd = null;
        for (Double v : navValues) {
            if (v == null || v <= 0) {
                continue;
            }
            peak = peak == null ? v : Math.max(peak, v);
            double dd = (peak - v) / peak;
            mdd = mdd == null ? dd : Math.max(mdd, dd);
        }
        return mdd;
    }

    /** 回合汇总（:1190-1205）：null 面（盈亏比/最大回撤无数据）不补零。 */
    public Map<String, Object> stats(long userId, String accountId) {
        List<Map<String, Object>> rounds = roundTrips(store.loadFills(userId, accountId));
        double wins = rounds.stream().filter(r -> num(r.get("pnl")) > 0).count();
        double sumWin = rounds.stream().filter(r -> num(r.get("pnl")) > 0).mapToDouble(r -> num(r.get("pnl"))).sum();
        List<Double> lossValues = rounds.stream().filter(r -> num(r.get("pnl")) <= 0)
                .map(r -> num(r.get("pnl"))).toList();
        double avgWin = wins > 0 ? sumWin / wins : 0.0;
        double avgLoss = lossValues.isEmpty() ? 0.0
                : Math.abs(lossValues.stream().mapToDouble(Double::doubleValue).sum() / lossValues.size());
        Double mdd = maxDrawdown(store.loadNav(userId, accountId).stream()
                .map(n -> n.get("nav") instanceof Number nv ? nv.doubleValue() : null).toList());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rounds", rounds.size());
        out.put("win_rate", rounds.isEmpty() ? 0.0 : PaperRules.round(wins / rounds.size() * 100, 2));
        out.put("profit_loss_ratio", avgLoss != 0 ? PaperRules.round(avgWin / avgLoss, 2) : null);
        out.put("avg_holding_days", rounds.isEmpty() ? 0.0
                : PaperRules.round(rounds.stream().mapToDouble(r -> num(r.get("holding_days"))).sum() / rounds.size(), 1));
        out.put("realized_pnl", PaperRules.round(rounds.stream().mapToDouble(r -> num(r.get("pnl"))).sum(), 2));
        out.put("max_drawdown", mdd != null ? PaperRules.round(mdd * 100, 2) : null);
        return out;
    }

    // ── NAV / 总览 ──

    /** day 收盘后各持仓标的 raw_close（定版用，:1032-1041）。 */
    public Map<String, Double> latestPricesFromDaily(long userId, String accountId, String day) {
        Map<String, Double> out = new TreeMap<>();
        LocalDate date = LocalDate.parse(day);
        for (var entry : positionsOrEmpty(userId, accountId).entrySet()) {
            String symbol = entry.getKey();
            Map<String, Object> pos = entry.getValue();
            if (num(pos.get("qty")) <= 0) {
                continue;
            }
            String assetType = String.valueOf(pos.getOrDefault("asset_type", "stock"));
            market.dailyBar(symbol, assetType, date)
                    .ifPresent(bar -> out.put(symbol, bar[1]));
        }
        return out;
    }

    /** 展示估值专用：按资产类型批量使用最近 raw close，缺价仍由 overview 按成本兜底。 */
    public Map<String, Double> latestDisplayPrices(long userId, String accountId) {
        return latestDisplayPrices(userId, List.of(accountId));
    }

    /** 多账户展示估值共用一次按资产类型的批量行情读取。 */
    public Map<String, Double> latestDisplayPrices(long userId, List<String> accountIds) {
        if (market == null) {
            return Map.of();
        }
        Map<String, Set<String>> symbolsByType = new LinkedHashMap<>();
        for (String accountId : accountIds) {
            for (var entry : positionsOrEmpty(userId, accountId).entrySet()) {
                if (num(entry.getValue().get("qty")) <= 0) {
                    continue;
                }
                String type = String.valueOf(entry.getValue().getOrDefault("asset_type", "stock"));
                symbolsByType.computeIfAbsent(type, ignored -> new LinkedHashSet<>()).add(entry.getKey());
            }
        }
        Map<String, Double> out = new TreeMap<>();
        symbolsByType.forEach((type, symbols) -> out.putAll(market.latestCloses(symbols, type)));
        return out;
    }

    /**
     * 某日净值 {date, cash, mv, nav}（:1044-1065）；缺行情按成本计（保守 +
     * 告警）。priceMap 显式给定时 estimating 面（跳过日线读取）。
     */
    public Map<String, Object> dailyNav(long userId, String accountId, String day,
                                        Map<String, Double> priceMap) {
        var accOpt = store.findAccount(userId, accountId);
        if (accOpt.isEmpty()) {
            return null;
        }
        Map<String, Object> acc = accOpt.get();
        Map<String, Map<String, Object>> positions = positionsOrEmpty(userId, accountId);
        Map<String, Double> prices = priceMap != null ? priceMap : latestPricesFromDaily(userId, accountId, day);
        List<String> missing = positions.entrySet().stream()
                .filter(e -> num(e.getValue().get("qty")) > 0 && !prices.containsKey(e.getKey()))
                .map(Map.Entry::getKey).toList();
        if (!missing.isEmpty()) {
            log.warn("paper nav {}: 缺行情按成本计: {}", day, missing);
        }
        double mv = 0;
        for (Map.Entry<String, Map<String, Object>> e : positions.entrySet()) {
            Map<String, Object> pos = e.getValue();
            if (num(pos.get("qty")) <= 0) {
                continue;
            }
            double price = prices.getOrDefault(e.getKey(), num(pos.get("avg_cost")));
            mv += num(pos.get("qty")) * price;
        }
        double cash = num(acc.get("cash"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", day);
        out.put("cash", PaperRules.round(cash, 2));
        out.put("mv", PaperRules.round(mv, 2));
        out.put("nav", PaperRules.round(cash + mv, 2));
        return out;
    }

    /**
     * 总览（:1096-1135）：账户未建 → 单键 {initialized:false}；holdings 按
     * symbol 排序；estimating = priceMap 非空（盘中实时估算面）。
     */
    public Map<String, Object> overview(long userId, String accountId, Map<String, Double> priceMap) {
        return overview(userId, accountId, priceMap, priceMap != null);
    }

    /** 展示总览；displayPrices 是日线基线与有效快照合并价，estimating 仅表示盘中快照。 */
    public Map<String, Object> overview(long userId, String accountId, Map<String, Double> priceMap,
                                        boolean estimating) {
        var accOpt = store.findAccount(userId, accountId);
        if (accOpt.isEmpty()) {
            return new LinkedHashMap<>(Map.of("initialized", false));
        }
        Map<String, Object> acc = accOpt.get();
        String today = PaperRules.cnToday();
        List<Map<String, Object>> holdings = new ArrayList<>();
        double mv = 0;
        Map<String, Map<String, Object>> positions = positionsOrEmpty(userId, accountId);
        for (Map.Entry<String, Map<String, Object>> e : new TreeMap<>(positions).entrySet()) {
            String symbol = e.getKey();
            Map<String, Object> pos = e.getValue();
            if (num(pos.get("qty")) <= 0) {
                continue;
            }
            double last = priceMap != null && priceMap.containsKey(symbol)
                    ? priceMap.get(symbol) : num(pos.get("avg_cost"));
            double qty = num(pos.get("qty"));
            double avgCost = num(pos.get("avg_cost"));
            mv += qty * last;
            Map<String, Object> holding = new LinkedHashMap<>();
            holding.put("symbol", symbol);
            holding.put("asset_type", String.valueOf(pos.getOrDefault("asset_type", "stock")));
            holding.put("qty", pos.get("qty"));
            holding.put("avg_cost", pos.get("avg_cost"));
            holding.put("last_price", PaperRules.round(last, 4));
            holding.put("market_value", PaperRules.round(qty * last, 2));
            holding.put("pnl", PaperRules.round(qty * (last - avgCost), 2));
            holding.put("pnl_pct", avgCost != 0 ? PaperRules.round((last / avgCost - 1) * 100, 2) : 0.0);
            holding.put("available_qty", PaperRules.availableOf(pos, today));
            holdings.add(holding);
        }
        double cash = num(acc.get("cash"));
        double initial = num(acc.get("initial_cash"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("initialized", true);
        out.put("account_id", accountId);
        out.put("account_name", acc.get("name") instanceof String s && !s.isEmpty() ? s : accountId);
        out.put("status", String.valueOf(acc.get("status")));
        out.put("queue_limit_orders", Boolean.TRUE.equals(acc.get("queue_limit_orders")));
        out.put("cash", PaperRules.round(cash, 2));
        out.put("market_value", PaperRules.round(mv, 2));
        out.put("total", PaperRules.round(cash + mv, 2));
        out.put("total_pnl", PaperRules.round(cash + mv - initial, 2));
        out.put("initial_cash", initial);
        out.put("estimating", estimating);
        out.put("holdings", holdings);
        return out;
    }

    // ── 内部 ──

    /** corp_action 应用（:532-542）：批次数量乘 factor、成本除 factor、available 同步。 */
    @SuppressWarnings("unchecked")
    static void applyCorpAction(Map<String, Object> pos, double factor) {
        for (Object o : (List<Object>) pos.getOrDefault("lots", new ArrayList<>())) {
            if (o instanceof Map<?, ?> rawLot) {
                ((Map<String, Object>) rawLot).put("qty",
                        PaperRules.round(num(rawLot.get("qty")) * factor, 6));
            }
        }
        double held = num(pos.get("qty"));
        pos.put("qty", PaperRules.round(held * factor, 6));
        double avg = num(pos.get("avg_cost"));
        pos.put("avg_cost", factor != 0 ? PaperRules.round(avg / factor, 6) : 0.0);
        pos.put("available_qty", PaperRules.availableOf(pos, null));
    }

    static Map<String, Object> emptyPosition(Map<String, Object> fill) {
        Map<String, Object> pos = new LinkedHashMap<>();
        pos.put("asset_type", String.valueOf(fill.getOrDefault("asset_type", "stock")));
        pos.put("qty", 0);
        pos.put("avg_cost", 0.0);
        pos.put("available_qty", 0);
        pos.put("lots", new ArrayList<>());
        return pos;
    }

    static Map<String, Object> newLot(String date, int qty) {
        Map<String, Object> lot = new LinkedHashMap<>();
        lot.put("date", date == null ? "" : date);
        lot.put("qty", qty);
        return lot;
    }

    private static List<?> lotList(Map<String, Object> pos) {
        Object lots = pos.get("lots");
        return lots instanceof List<?> list ? list : List.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> positionsOrEmpty(long userId, String accountId) {
        return store.loadPositions(userId, accountId)
                .map(doc -> doc.get("positions") instanceof Map<?, ?> p
                        ? (Map<String, Map<String, Object>>) p : Map.<String, Map<String, Object>>of())
                .orElse(Map.of());
    }

    static int daysBetween(String d1, String d2) {
        try {
            return (int) (LocalDate.parse(d2).toEpochDay() - LocalDate.parse(d1).toEpochDay());
        } catch (DateTimeParseException e) {
            return 0;
        }
    }

    /** Number → double（null/非数值 0——投影面通用 helper）。 */
    public static double num(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0.0;
    }
}
