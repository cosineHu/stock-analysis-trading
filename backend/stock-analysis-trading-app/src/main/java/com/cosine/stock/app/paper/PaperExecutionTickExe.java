package com.cosine.stock.app.paper;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.app.screener.ScreenerStage1Exe;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeMerge;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 执行通道信号评估与下单面（票03/04；对偶上游 service.py :214-678）：
 *
 * <ul>
 *   <li><b>tick 门序逐字</b>（:236-259）：check_revision → _check_account →
 *       pre-open 卖单重提（&lt;09:25 且 exits 非空）→ risk_tick（连续竞价）→
 *       日评估门（weekday + ≥15:05 + last_bar 幂等 + enriched 分区日 == 当日
 *       ——本仓收盘确认门，spec 关键决定 4）→ 信号计算（per-(revision,day)
 *       缓存扇出）→ check_revision 复检 → 扇出 → last_bar=day；</li>
 *   <li><b>信号 glue</b>：复用黄金路径 {@code ScreenerStage1Exe.select} →
 *       {@code ScreenerMarketView.loadWindows} → {@code prefixWindow} →
 *       {@code strategy.evaluate}（保留 exit 通道与 score——ScreenerRunExe
 *       同形状；本仓策略即信号，entry/exit_signals 列表仅冻结记录）；
 *       组合 id 逐子评估后 mergeResults 融合（checkpoint §三十二，exit 通道
 *       上游 runtime 面恒空——组合退出走 max_hold/风控）；</li>
 *   <li><b>扇出数学逐字</b>（:378-505）：blocked 集 / score 门降序 /
 *       slots / budget=min(现金-预留, 敞口-市值-预留, 目标×n) / 佣金裕量
 *       qty / 逐单扣减；exit 意图先存后提交；幂等 token
 *       {@code strategy-exec:sha256(revision|bar|symbol|side|reason)[:24]:reason}；</li>
 *   <li><b>风控逐字</b>（:570-678）：新鲜度双闸（quoteAgeMs ≤90s + per-symbol
 *       epochMillis ≤90s）、raw 价、入场成交基准 + corp_action factor 调整、
 *       peak 观察、T+1 抑制、最高阈值优先；触发 → market 卖（ref=新鲜 raw 价）；
 *       行情缺失/过期 → 诚实等待零触发。</li>
 * </ul>
 */
@Component
public class PaperExecutionTickExe {

    private static final Logger log = LoggerFactory.getLogger(PaperExecutionTickExe.class);
    private static final ZoneId BEIJING = MarketSessions.CN_TZ;
    private static final LocalTime PRE_OPEN = LocalTime.of(9, 25);
    private static final LocalTime DAILY_RUN = LocalTime.of(15, 5);
    private static final long FRESH_WINDOW_MS = 90_000;
    /** 风控卖出（reason 不在集合内才走 market——上游 :545 同语义）。 */
    private static final Set<String> SIGNAL_EXIT_REASONS = Set.of("signal", "max_hold");

    private final PaperExecutionStore store;
    private final PaperExecutionSnapshotExe snapshots;
    private final PaperExecutionServiceExe service;
    private final PaperAccountStore accounts;
    private final PaperOrderExe orders;
    private final PaperLedger ledger;
    private final StrategyRegistry registry;
    private final com.cosine.stock.app.screener.CompositeStrategyStore compositeStore;
    private final ScreenerStage1Exe stage1;
    private final ScreenerMarketView marketView;
    private final ParquetEnrichedRepository enriched;
    private final SnapshotCache snapshotCache;

    public PaperExecutionTickExe(PaperExecutionStore store, PaperExecutionSnapshotExe snapshots,
                                 PaperExecutionServiceExe service, PaperAccountStore accounts,
                                 PaperOrderExe orders, PaperLedger ledger, StrategyRegistry registry,
                                 com.cosine.stock.app.screener.CompositeStrategyStore compositeStore,
                                 ScreenerStage1Exe stage1, ScreenerMarketView marketView,
                                 ParquetEnrichedRepository enriched, SnapshotCache snapshotCache) {
        this.store = store;
        this.snapshots = snapshots;
        this.service = service;
        this.accounts = accounts;
        this.orders = orders;
        this.ledger = ledger;
        this.registry = registry;
        this.compositeStore = compositeStore;
        this.stage1 = stage1;
        this.marketView = marketView;
        this.enriched = enriched;
        this.snapshotCache = snapshotCache;
    }

    /** 停机旗（调度器 @PreDestroy 置位——每次提交前复检）。 */
    private volatile boolean stopping;

    public void stop() {
        this.stopping = true;
    }

    /** 一次 tick：遍历全部用户 × 绑定账户，仅 enabled 账户评估；单账户异常隔离。 */
    public void tick() {
        if (stopping) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(BEIJING);
        Map<String, SignalResult> results = new LinkedHashMap<>();   // per-(revision|day) 缓存
        for (Long userId : store.listUserIds()) {
            for (Map<String, Object> state : store.listAll(userId)) {
                if (stopping) {
                    return;
                }
                if (!Boolean.TRUE.equals(state.get("enabled"))) {
                    continue;
                }
                String accountId = String.valueOf(state.get("account"));
                try {
                    tickAccount(userId, accountId, state, now, results);
                } catch (Exception e) {
                    boolean domain = e instanceof BizException;
                    log.warn("paper-execution tick {} failed: {}", accountId,
                            SafeEcho.sanitize(e.toString()));
                    state.put("enabled", false);
                    state.put("status", "blocked");
                    state.put("message", domain ? e.getMessage()
                            : "策略跟单计算或存储失败，请检查数据与后端日志后恢复");
                    store.appendEvent(userId, accountId, state, "", "buy", "blocked", state.get("message").toString(), null);
                    try {
                        store.save(userId, accountId, state);
                    } catch (RuntimeException ignored) {
                        // 状态落盘失败已无更好的动作——日志即终
                    }
                }
            }
        }
    }

    // ── 单账户 tick（门序逐字） ──

    void tickAccount(long userId, String accountId, Map<String, Object> state,
                     LocalDateTime now, Map<String, SignalResult> results) {
        Map<String, Object> snapshot = cast(state.get("snapshot"));
        snapshots.checkRevision(snapshot);   // 第一道指纹闸
        ReentrantLock lock = accounts.lockFor(userId, accountId);
        lock.lock();
        try {
            Map<String, Object> acc = service.checkAccount(userId, accountId, snapshot);

            // pre-open 卖单重提（:236-245）
            if (now.getDayOfWeek().getValue() <= 4 && now.toLocalTime().isBefore(PRE_OPEN)) {
                Map<String, Object> exits = exitsOf(state);
                if (!exits.isEmpty()) {
                    resubmitSellIntents(userId, accountId, state, acc, now.toLocalDate().toString(), false);
                }
            }
            riskTick(userId, accountId, state, acc, now);

            // 日评估门（:247-259 逐条）
            String today = now.toLocalDate().toString();
            if (now.getDayOfWeek().getValue() >= 5 || now.toLocalTime().isBefore(DAILY_RUN)) {
                state.put("status", "waiting");
                state.put("message", "等待交易日收盘确认；盘中仅检查保护性风控");
                return;
            }
            if (today.equals(String.valueOf(state.get("last_bar")))) {
                state.put("status", "running");
                state.put("message", "当日信号已处理，等待下一交易日");
                return;
            }
            LocalDate latest = enriched.latestPartitionDate();
            if (latest == null || !today.equals(latest.toString())) {
                state.put("status", "waiting");
                state.put("message", "日线数据未更新到当日，不回放历史信号");
                return;
            }
            if (snapshotCache.size() == 0) {
                state.put("status", "waiting");
                state.put("message", "收盘快照尚未确认，请检查行情源与数据同步");
                return;
            }

            // per-(revision,day) 缓存扇出（:260-302）
            String cacheKey = state.get("revision") + "|" + today;
            SignalResult result = results.computeIfAbsent(cacheKey,
                    k -> computeSignals(snapshot, today));
            snapshots.checkRevision(snapshot);   // 评估后复检（:303）
            dailyOrders(userId, accountId, state, acc, result, today);
            state.put("last_bar", today);
            state.put("status", "running");
            state.put("message", "当日逐股信号已处理");
        } finally {
            state.put("checked_at", PaperRules.cnNowIso());
            store.save(userId, accountId, state);
            lock.unlock();
        }
    }

    // ── 信号计算（黄金路径 glue） ──

    /** 当日进出场命中集 + raw 收盘价（评估循环 = ScreenerRunExe.evaluate 形状保留 exit）。 */
    record SignalResult(Map<String, Double> entryScores, Set<String> exitSymbols,
                        Map<String, Double> prices) { }

    SignalResult computeSignals(Map<String, Object> snapshot, String day) {
        String strategyId = String.valueOf(snapshot.get("strategy_id"));
        BuiltinStrategy strategy = registry.find(strategyId).orElse(null);
        CompositeStrategy combo = strategy == null
                ? compositeStore.find(strategyId).orElse(null) : null;
        if (strategy == null && combo == null) {
            throw PaperExecutionStore.domainError("策略不存在: " + strategyId);
        }
        List<String> pool = snapshot.get("symbols") instanceof List<?> s
                ? s.stream().map(String::valueOf).toList() : null;
        var stage1Result = stage1.select(LocalDate.parse(day), pool);
        if (!stage1Result.ready()) {
            throw PaperExecutionStore.domainError("日线数据未更新到当日，不回放历史信号");
        }
        Map<String, Object> paramsMap = cast(snapshot.get("params"));

        Map<String, List<StrategyBar>> windows = marketView.loadWindows(
                stage1Result.candidates().stream().map(ScreenerStage1Exe.Candidate::symbol).toList(),
                LocalDate.parse(day));
        List<StrategyWindow> aligned = new ArrayList<>();
        for (var candidate : stage1Result.candidates()) {
            var bars = windows.get(candidate.symbol());
            if (bars == null || bars.isEmpty()) {
                continue;
            }
            StrategyWindow window = ScreenerMarketView.prefixWindow(candidate.symbol(), bars,
                    LocalDate.parse(day));
            if (!window.isEmpty() && window.latest().date().equals(LocalDate.parse(day))) {
                aligned.add(window);
            }
        }
        Map<String, Double> prices = new TreeMap<>();
        for (StrategyWindow window : aligned) {
            StrategyBar bar = window.latest();
            if (bar.rawClose() > 0) {
                prices.put(window.symbol(), bar.rawClose());
            }
        }
        if (combo != null) {
            return compositeSignals(combo, paramsMap, aligned, prices);
        }
        var params = StrategyParams.of(strategy.paramsSchema(), paramsMap);
        Map<String, Double> entryScores = new LinkedHashMap<>();
        Set<String> exitSymbols = new LinkedHashSet<>();
        recordAligned(strategy, params, aligned, entryScores, exitSymbols);
        return new SignalResult(entryScores, exitSymbols, prices);
    }

    /**
     * 组合信号（checkpoint §三十二，§十二诚实边界末项收口；上游 runtime 面同语义）：
     * 子策略逐个评估（paper 快照无逐子配置面 → META 缺省参数，诚实边界——上游
     * runtime 组合走子策略各自保存配置），entry 经 {@link CompositeMerge#mergeResults}
     * 融合（union/intersect + min_confirm + 排名归一加权，子分已含 §二十九 真截面分），
     * 按 fused 分降序输出（上游引擎组合行序同构——买入扇出遍历序一致）。
     *
     * <p><b>exit 通道诚实边界</b>：上游 runtime 合并（composite.py merge_results）
     * 仅产出 entry 分数面、exit_signal_hits 恒空——组合 paper 持仓退出走 max_hold/
     * 风控规则（本仓 tick 门同款），不臆造逐子 exit 归因面。
     */
    private SignalResult compositeSignals(CompositeStrategy combo, Map<String, Object> paramsMap,
                                          List<StrategyWindow> aligned,
                                          Map<String, Double> prices) {
        StrategyParams comboParams = StrategyParams.of(combo.paramsSchema(), paramsMap);
        List<Map<String, Double>> childScores = new ArrayList<>();
        double[] weights = new double[combo.children().size()];
        for (int i = 0; i < combo.children().size(); i++) {
            CompositeStrategy.Child child = combo.children().get(i);
            weights[i] = child.weight();
            if (compositeStore.find(child.strategyId()).isPresent()) {
                // 上游两阶段引用校验同款：composite 子策略必须是叶子
                throw PaperExecutionStore.domainError(
                        "组合子策略不可嵌套: " + child.strategyId());
            }
            BuiltinStrategy childStrategy = registry.find(child.strategyId())
                    .orElseThrow(() -> PaperExecutionStore.domainError(
                            "组合子策略不存在: " + child.strategyId()));
            Map<String, Double> scores = new LinkedHashMap<>();
            Set<String> ignoredExits = new LinkedHashSet<>();
            recordAligned(childStrategy,
                    StrategyParams.defaults(childStrategy.paramsSchema()), aligned,
                    scores, ignoredExits);
            childScores.add(scores);
        }
        Map<String, Double> fused = CompositeMerge.mergeResults(childScores, weights,
                comboParams.string("merge_mode"), comboParams.integer("min_confirm"));
        List<Map.Entry<String, Double>> ranked = new ArrayList<>(fused.entrySet());
        ranked.sort(Map.Entry.<String, Double>comparingByValue().reversed());
        Map<String, Double> entryScores = new LinkedHashMap<>();
        for (Map.Entry<String, Double> e : ranked) {
            entryScores.put(e.getKey(), e.getValue());
        }
        return new SignalResult(entryScores, Set.of(), prices);
    }

    private static void recordAligned(BuiltinStrategy strategy, StrategyParams params,
                                      List<StrategyWindow> aligned,
                                      Map<String, Double> entryScores, Set<String> exitSymbols) {
        if (strategy instanceof CrossSectionalStrategy crossSectional) {
            List<StrategySignal> signals = crossSectional.evaluateCrossSection(aligned, params);
            for (int i = 0; i < aligned.size(); i++) {
                recordSignal(aligned.get(i), signals.get(i), entryScores, exitSymbols);
            }
        } else {
            for (StrategyWindow window : aligned) {
                recordSignal(window, strategy.evaluate(window, params), entryScores, exitSymbols);
            }
        }
    }

    private static void recordSignal(StrategyWindow window, StrategySignal signal,
                                     Map<String, Double> entryScores, Set<String> exitSymbols) {
        if (signal.hit()) {
            entryScores.put(window.symbol(), signal.score());
        }
        if (signal.exit()) {
            exitSymbols.add(window.symbol());
        }
    }

    // ── 扇出（_daily_orders :378-505 逐条） ──

    void dailyOrders(long userId, String accountId, Map<String, Object> state,
                     Map<String, Object> acc, SignalResult result, String day) {
        Map<String, Object> snapshot = cast(state.get("snapshot"));
        Map<String, Object> overrides = cast(snapshot.get("overrides"));
        Map<String, Object> fees = cast(snapshot.get("fees"));
        int maxPositions = ((Number) snapshot.get("max_positions")).intValue();
        double maxExposure = ((Number) snapshot.get("max_exposure_pct")).doubleValue();
        Double scoreMin = nullableDouble(overrides.get("score_min"));
        Double scoreMax = nullableDouble(overrides.get("score_max"));

        ReentrantLock lock = accounts.lockFor(userId, accountId);
        lock.lock();
        try {
            Map<String, Map<String, Object>> positions = positionsOf(userId, accountId);
            var allOrders = accounts.listOrders(userId, accountId);

            // exit 意图（:397-410）：持仓 ∩ exit 集 / max_hold
            Map<String, Object> exits = exitsOf(state);
            int maxHold = overrides.get("max_hold_days") instanceof Number mh ? mh.intValue() : 0;
            Set<String> heldSymbols = new LinkedHashSet<>();
            for (var e : positions.entrySet()) {
                if (PaperLedger.num(e.getValue().get("qty")) > 0) {
                    heldSymbols.add(e.getKey());
                }
            }
            for (String symbol : heldSymbols) {
                if (result.exitSymbols().contains(symbol)) {
                    exits.putIfAbsent(symbol, intent("signal", day, result.prices().get(symbol)));
                } else if (maxHold > 0
                        && holdingDays(enrichedPartitionDates(), buyDate(positions.get(symbol)), day) >= maxHold) {
                    exits.putIfAbsent(symbol, intent("max_hold", day, result.prices().get(symbol)));
                }
            }
            store.save(userId, accountId, state);   // exits 先存后提交（:411）

            // 卖出意图提交（:532-568）
            submitSellIntents(userId, accountId, state, acc, day, false, result.prices());

            // 买入选择（:413-452）
            Set<String> blocked = new HashSet<>(heldSymbols);
            for (Map<String, Object> o : allOrders) {
                if ("pending".equals(o.get("status")) && "buy".equals(o.get("side"))) {
                    blocked.add(String.valueOf(o.get("symbol")));
                }
                if (day.equals(String.valueOf(o.get("created_at")).substring(0, Math.min(10,
                        String.valueOf(o.get("created_at")).length())))
                        && "sell".equals(o.get("side"))) {
                    blocked.add(String.valueOf(o.get("symbol")));
                }
            }
            blocked.addAll(exits.keySet());
            List<Map.Entry<String, Double>> selected = new ArrayList<>();
            // rows 顺序 = 引擎序（aligned symbol 升序）——直接遍历 entryScores（插入序同引擎序）
            for (var e : result.entryScores().entrySet()) {
                String symbol = e.getKey();
                if (blocked.contains(symbol) || selectedContains(selected, symbol)) {
                    continue;
                }
                if (scoreMin != null || scoreMax != null) {
                    Double score = e.getValue();
                    if (score == null) {
                        throw PaperExecutionStore.domainError("买入评分无法计算");
                    }
                    if (scoreMin != null && score < scoreMin || scoreMax != null && score > scoreMax) {
                        continue;
                    }
                }
                if (!(result.prices().get(symbol) != null && result.prices().get(symbol) > 0)) {
                    throw PaperExecutionStore.domainError("入场标的缺少有效不复权价格");
                }
                selected.add(Map.entry(symbol, e.getValue()));
            }
            // score_weight 时 NaN 评分拒绝（上游 :452 同）；equal 模式保持引擎稳定序
            if ("score_weight".equals(String.valueOf(snapshot.get("position_sizing")))) {
                for (var s : selected) {
                    if (s.getValue() == null || s.getValue().isNaN()) {
                        throw PaperExecutionStore.domainError("入场评分无效，不能确定买入顺序");
                    }
                }
                selected.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
            }

            // 容量（:453-469）
            int pendingBuys = 0;
            double reserved = 0;
            for (Map<String, Object> o : allOrders) {
                if ("pending".equals(o.get("status")) && "buy".equals(o.get("side"))) {
                    pendingBuys++;
                    reserved += reservedOf(o, acc);
                }
            }
            for (String symbol : heldSymbols) {
                if (!(result.prices().get(symbol) != null && result.prices().get(symbol) > 0)) {
                    throw PaperExecutionStore.domainError("持仓缺少当日价格，不能可靠计算敞口");
                }
            }
            double mv = 0;
            for (String symbol : heldSymbols) {
                double qty = PaperLedger.num(positions.get(symbol).get("qty"));
                mv += qty * result.prices().get(symbol);
            }
            double equity = PaperLedger.num(acc.get("cash")) + mv;
            double available = Math.max(0, PaperLedger.num(acc.get("cash")) - reserved);
            double capacity = Math.max(0, equity * maxExposure - mv - reserved);
            double target = equity * maxExposure / Math.max(maxPositions, 1);
            int slots = Math.max(0, maxPositions - Math.max(heldSymbols.size(), pendingBuys));
            selected = selected.subList(0, Math.min(selected.size(), slots));
            if (selected.isEmpty()) {
                return;
            }
            double budget = Math.min(available, Math.min(capacity, target * selected.size()));

            // 分配（:470-496）
            boolean scoreWeight = "score_weight".equals(String.valueOf(snapshot.get("position_sizing")));
            double weightSum = 0;
            for (var s : selected) {
                weightSum += scoreWeight ? (s.getValue().isNaN() ? 1.0 : s.getValue()) : 1.0;
            }
            if (weightSum <= 0 || Double.isNaN(weightSum)) {
                weightSum = selected.size();
            }
            double commissionPct = PaperLedger.num(fees.get("commission_pct"));
            double slippageBps = PaperLedger.num(fees.get("slippage_bps"));
            for (var s : selected) {
                double weight = scoreWeight ? (s.getValue().isNaN() ? 1.0 : s.getValue()) : 1.0;
                double allocation = Math.min(budget * weight / weightSum,
                        Math.min(target, Math.min(available, capacity)));
                double price = result.prices().get(s.getKey());
                double amount = Math.max(0, allocation - PaperRules.MIN_COMMISSION)
                        / (1 + commissionPct + slippageBps / 10000);
                int qty = PaperRules.qtyFromAmount(amount, price);
                if (qty <= 0) {
                    store.appendEvent(userId, accountId, state, s.getKey(), "buy", "signal",
                            "预算不足一手，未下单", null);
                    continue;
                }
                var order = submit(userId, accountId, state, s.getKey(), "buy", qty,
                        "next_open", price, day, "signal");
                double cost = reservedOf(order, acc);
                available -= cost;
                capacity -= cost;
            }
        } finally {
            lock.unlock();
        }
    }

    // ── 卖出意图（:532-568） ──

    private void resubmitSellIntents(long userId, String accountId, Map<String, Object> state,
                                     Map<String, Object> acc, String day, boolean market) {
        submitSellIntents(userId, accountId, state, acc, day, market, Map.of());
    }

    private void submitSellIntents(long userId, String accountId, Map<String, Object> state,
                                   Map<String, Object> acc, String day, boolean market,
                                   Map<String, Double> prices) {
        Map<String, Object> exits = exitsOf(state);
        Map<String, Map<String, Object>> positions = positionsOf(userId, accountId);
        for (var e : new LinkedHashMap<>(exits).entrySet()) {
            String symbol = e.getKey();
            Map<String, Object> intent = cast(e.getValue());
            Map<String, Object> pos = positions.get(symbol);
            if (pos == null || PaperLedger.num(pos.get("qty")) <= 0) {
                exits.remove(symbol);   // 已平——意图完成
                continue;
            }
            String reason = String.valueOf(intent.get("reason"));
            Double price = intent.get("price") instanceof Number n && n.doubleValue() > 0
                    ? n.doubleValue() : prices.get(symbol);
            if (price == null) {
                continue;   // 缺参考价——等待（不猜）
            }
            var capacity = orders.sellCapacity(userId, accountId, symbol);
            if (capacity == null) {
                exits.remove(symbol);
                continue;
            }
            int qty = PaperRules.normalizeQty(Math.max(0, capacity.available() - capacity.pendingSell()));
            if (qty <= 0) {
                continue;   // T+1 未到——意图保留次日重试
            }
            String orderType = market && !SIGNAL_EXIT_REASONS.contains(reason) ? "market" : "next_open";
            submit(userId, accountId, state, symbol, "sell", qty, orderType, price, day, reason);
        }
    }

    // ── 提交（_submit :337-376；token 幂等） ──

    Map<String, Object> submit(long userId, String accountId, Map<String, Object> state,
                               String symbol, String side, int qty, String orderType,
                               double refPrice, String day, String reason) {
        if (stopping) {
            return Map.of();
        }
        String revision = String.valueOf(state.get("revision"));
        String token = PaperExecutionSnapshotExe.sha256Hex(
                revision + "|" + day + "|" + symbol + "|" + side + "|" + reason).substring(0, 24);
        String source = PaperExecutionServiceExe.ORDER_SOURCE_PREFIX + token + ":" + reason;
        for (Map<String, Object> o : accounts.listOrders(userId, accountId)) {
            if (source.equals(String.valueOf(o.get("source")))) {
                return cast(o);   // 重启安全去重
            }
            if ("pending".equals(o.get("status")) && symbol.equals(o.get("symbol"))
                    && side.equals(o.get("side"))) {
                return cast(o);   // 同向挂单去重
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", symbol);
        body.put("side", side);
        body.put("qty", qty);
        body.put("order_type", orderType);
        body.put("ref_price", refPrice);
        body.put("source", source);
        try {
            Map<String, Object> order = orders.createOrder(userId, accountId, body);
            store.appendEvent(userId, accountId, state, symbol, side, reason,
                    "已提交委托", String.valueOf(order.get("id")));
            return order;
        } catch (BizException e) {
            store.appendEvent(userId, accountId, state, symbol, side, reason, e.getMessage(), null);
            return Map.of();
        }
    }

    // ── 风控（_risk_tick :570-678） ──

    void riskTick(long userId, String accountId, Map<String, Object> state,
                  Map<String, Object> acc, LocalDateTime now) {
        if (!MarketSessions.isContinuousSession(now.atZone(BEIJING))) {
            return;
        }
        Map<String, Object> snapshot = cast(state.get("snapshot"));
        Map<String, Object> overrides = cast(snapshot.get("overrides"));
        boolean hasRiskConfig = nullableDouble(overrides.get("stop_loss")) != null
                || nullableDouble(overrides.get("take_profit")) != null
                || nullableDouble(overrides.get("trailing_stop")) != null
                || nullableDouble(overrides.get("trailing_take_profit_activate")) != null;
        Map<String, Object> exits = exitsOf(state);
        if (exits.isEmpty() && !hasRiskConfig) {
            return;
        }
        Long age = snapshotCache.quoteAgeMs();
        if (age == null || age < 0 || age > FRESH_WINDOW_MS) {
            state.put("risk_message", "实时快照过期，保护性风控等待新鲜行情");
            return;
        }
        String today = now.toLocalDate().toString();
        Map<String, Double> livePrices = new TreeMap<>();
        long nowMs = System.currentTimeMillis();
        for (SnapshotQuote q : snapshotCache.values()) {
            if (q.lastPrice() == null || q.epochMillis() == null
                    || nowMs - q.epochMillis() < 0 || nowMs - q.epochMillis() > FRESH_WINDOW_MS) {
                continue;   // 逐标的新鲜度（缺时间戳/过期 → 不采信）
            }
            livePrices.put(q.symbol(), q.lastPrice());
        }
        if (livePrices.isEmpty()) {
            state.put("risk_message", "实时快照缺少时间戳，保护性风控等待可确认行情");
            return;
        }
        Map<String, Map<String, Object>> positions = positionsOf(userId, accountId);
        boolean allFresh = true;
        for (String symbol : heldSymbolsOf(positions)) {
            if (!livePrices.containsKey(symbol)) {
                allFresh = false;
            }
        }
        state.put("risk_message", allFresh ? "实时风控运行中" : "部分持仓行情过期，等待新鲜快照");

        for (String symbol : heldSymbolsOf(positions)) {
            Double price = livePrices.get(symbol);
            if (price == null) {
                continue;
            }
            var buyFill = lastBuyFill(userId, accountId, symbol);
            if (buyFill.isEmpty()) {
                throw PaperExecutionStore.domainError("持仓缺少入场成交，无法计算风控基准");
            }
            double entry = PaperLedger.num(buyFill.get().get("price"));
            double factor = corpFactorAfter(userId, accountId, symbol,
                    ((Number) buyFill.get().get("seq")).longValue());
            entry = factor != 0 ? entry / factor : entry;
            Map<String, Object> riskMap = riskOf(state);
            @SuppressWarnings("unchecked")
            Map<String, Object> prev = riskMap.get(symbol) instanceof Map<?, ?> p ? cast(p) : null;
            double peak;
            if (prev != null && String.valueOf(prev.get("entry_order")).equals(
                    String.valueOf(buyFill.get().get("order_id")))) {
                double prevPeak = PaperLedger.num(prev.get("peak"));
                double prevFactor = PaperLedger.num(prev.get("factor"));
                peak = prevFactor != 0 ? prevPeak * prevFactor / factor : entry;
            } else {
                peak = entry;
            }
            peak = Math.max(peak, price);
            Map<String, Object> observation = new LinkedHashMap<>();
            observation.put("entry_order", buyFill.get().get("order_id"));
            observation.put("peak", peak);
            observation.put("factor", factor);
            riskMap.put(symbol, observation);

            // T+1 抑制：入场当日只观察不触发（:641）
            String buyDate = String.valueOf(buyFill.get().get("date"));
            if (buyDate.compareTo(today) >= 0) {
                continue;
            }
            String reason = riskReason(overrides, entry, peak, price);
            if (reason == null) {
                continue;
            }
            exits.putIfAbsent(symbol, intent(reason, today, price));
            store.save(userId, accountId, state);   // 先存后提交
            submitSellIntents(userId, accountId, state, acc, today, true, livePrices);
        }
    }

    /** risk_reason（:661-678）：最高阈值优先；无触发 null。 */
    static String riskReason(Map<String, Object> overrides, double entry, double peak, double price) {
        Double best = null;
        String reason = null;
        Double stop = nullableDouble(overrides.get("stop_loss"));
        if (stop != null) {
            double threshold = entry * (1 - Math.abs(stop));
            if (price <= threshold && (best == null || threshold > best)) {
                best = threshold;
                reason = "stop_loss";
            }
        }
        Double trail = nullableDouble(overrides.get("trailing_stop"));
        if (trail != null) {
            double threshold = peak * (1 - Math.abs(trail));
            if (price <= threshold && (best == null || threshold > best)) {
                best = threshold;
                reason = "trailing_stop";
            }
        }
        Double activate = nullableDouble(overrides.get("trailing_take_profit_activate"));
        Double drawdown = nullableDouble(overrides.get("trailing_take_profit_drawdown"));
        if (activate != null && drawdown != null && entry > 0 && peak / entry - 1 >= activate) {
            double threshold = peak * (1 - drawdown);
            if (price <= threshold && (best == null || threshold > best)) {
                best = threshold;
                reason = "trailing_take_profit";
            }
        }
        if (reason != null) {
            return reason;
        }
        Double take = nullableDouble(overrides.get("take_profit"));
        if (take != null && price >= entry * (1 + Math.abs(take))) {
            return "take_profit";
        }
        return null;
    }

    // ── helpers ──

    private Optional<Map<String, Object>> lastBuyFill(long userId, String accountId, String symbol) {
        Map<String, Object> best = null;
        for (Map<String, Object> f : accounts.loadFills(userId, accountId)) {
            if (!"fill".equals(String.valueOf(f.getOrDefault("kind", "fill")))
                    || !"buy".equals(f.get("side")) || !symbol.equals(f.get("symbol"))) {
                continue;
            }
            long seq = f.get("seq") instanceof Number n ? n.longValue() : 0;
            long bestSeq = best != null && best.get("seq") instanceof Number n ? n.longValue() : -1;
            if (seq >= bestSeq) {
                best = f;
            }
        }
        return Optional.ofNullable(best);
    }

    /** 入场成交之后的 corp_action 因子积（上游 :626-640 同语义）。 */
    private double corpFactorAfter(long userId, String accountId, String symbol, long afterSeq) {
        double factor = 1.0;
        for (Map<String, Object> f : accounts.loadFills(userId, accountId)) {
            if (!"corp_action".equals(f.get("kind")) || !symbol.equals(f.get("symbol"))) {
                continue;
            }
            long seq = f.get("seq") instanceof Number n ? n.longValue() : 0;
            if (seq > afterSeq && f.get("factor") instanceof Number n && n.doubleValue() > 0) {
                factor *= n.doubleValue();
            }
        }
        return factor;
    }

    /** max_hold 交易日口径：start &lt; d ≤ day 的交易日数（上游 _holding_days :507-530）。 */
    static int holdingDays(List<LocalDate> tradingDatesAsc, String startDate, String day) {
        int count = 0;
        for (LocalDate d : tradingDatesAsc) {
            if (d.isAfter(LocalDate.parse(startDate)) && !d.isAfter(LocalDate.parse(day))) {
                count++;
            }
        }
        return count;
    }

    private List<LocalDate> enrichedPartitionDates() {
        List<LocalDate> desc = enriched.partitionDatesDesc();
        List<LocalDate> asc = new ArrayList<>(desc);
        Collections.reverse(asc);
        return asc;
    }

    private static double reservedOf(Map<String, Object> order, Map<String, Object> acc) {
        int qty = order.get("qty") instanceof Number n ? n.intValue() : 0;
        double ref = order.get("ref_price") instanceof Number n ? n.doubleValue() : 0.0;
        double slip = PaperLedger.num(acc.get("slippage_bps"));
        return qty * ref * (1 + slip / 10000)
                + PaperRules.buyFee(qty, ref, PaperLedger.num(acc.get("commission_pct")));
    }

    private static boolean selectedContains(List<Map.Entry<String, Double>> selected, String symbol) {
        return selected.stream().anyMatch(s -> s.getKey().equals(symbol));
    }

    private static Map<String, Object> intent(String reason, String bar, Double price) {
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("reason", reason);
        intent.put("bar", bar);
        intent.put("price", price);
        return intent;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> positionsOf(long userId, String accountId) {
        return accounts.loadPositions(userId, accountId)
                .map(doc -> doc.get("positions") instanceof Map<?, ?> p
                        ? (Map<String, Map<String, Object>>) p
                        : Map.<String, Map<String, Object>>of())
                .orElse(Map.of());
    }

    private static Set<String> heldSymbolsOf(Map<String, Map<String, Object>> positions) {
        Set<String> out = new LinkedHashSet<>();
        for (var e : positions.entrySet()) {
            if (PaperLedger.num(e.getValue().get("qty")) > 0) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    private static String buyDate(Map<String, Object> pos) {
        if (pos != null && pos.get("lots") instanceof List<?> lots && !lots.isEmpty()
                && lots.get(0) instanceof Map<?, ?> lot) {
            return String.valueOf(lot.get("date"));
        }
        return "0000-01-01";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> exitsOf(Map<String, Object> state) {
        if (!(state.get("exits") instanceof Map)) {
            state.put("exits", new LinkedHashMap<>());
        }
        return (Map<String, Object>) state.get("exits");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> riskOf(Map<String, Object> state) {
        if (!(state.get("risk") instanceof Map)) {
            state.put("risk", new LinkedHashMap<>());
        }
        return (Map<String, Object>) state.get("risk");
    }

    private static Double nullableDouble(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }
}
