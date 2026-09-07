package com.cosine.stock.app.monitor;

import com.cosine.stock.app.pipeline.PipelineCompletionListener;
import com.cosine.stock.app.pipeline.PostMarketPipeline;
import com.cosine.stock.app.realtime.QuoteTickListener;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.screener.LadderOfficialExe;
import com.cosine.stock.app.screener.ScreenerFields;
import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.app.screener.ScreenerStage1Exe;
import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.monitor.MonitorEvaluate;
import com.cosine.stock.domain.monitor.MonitorRuleFields;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.monitor.MonitorRuleRepository;
import com.cosine.stock.infrastructure.storage.monitor.MonitorRuleRepository.MonitorRuleRow;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 盘中评估引擎（票 M3-05）：全局单例编排——「读全部用户 enabled 规则 → 按类型
 * 分派求值 → 命中经 {@link AlertEventPublisher} 发布 → cooldown 去重」。
 * 求值核心为 domain 纯函数（{@link MonitorEvaluate}），本类只做编排与数据面装配。
 * 语义镜像 TSP app/strategy/monitor.py MonitorRuleEngine（port-trace 同票登记）。
 *
 * <p><b>两个驱动点</b>（均 app→app 轻量接口，不引入新调度线程）：
 * <ol>
 *   <li>盘中——{@link QuoteTickListener}：行情轮询每轮快照落缓存后一轮评估
 *       （竞价窗口内先跑竞价落定专项轮，再跑主轮）；</li>
 *   <li>盘后——{@link PipelineCompletionListener}：盘后管道 SUCCEEDED 后跑
 *       date/日频族评估（盘中轮同样检查 date，幂等靠 cooldown）。</li>
 * </ol>
 *
 * <p><b>门禁与状态</b>：管线总开关关闭（app.pipeline.enabled=false，离线演练
 * flags）时引擎禁用——两个驱动点直接跳过并留观测计数；{@link #status()} 供
 * 未来 admin/观测端点查询（enabled/轮次计数/冷却登记数/竞价跳过原因）。
 *
 * <p><b>本票四类型求值</b>（ladder/market/abnormal/volume_delta/sector 为票06
 * 与数据面缺口域——skip 留 debug 痕，runtime_warning 语义票03 保存面已声明
 * 不重复）：
 * <ul>
 *   <li><b>price/signal</b>：条件树（field∈白名单 + op 比较 + AND/OR）对「最新行
 *       快照」求值 = enriched 最新日 bar（指标全列）+ 盘中快照价覆盖
 *       （SnapshotCache 命中优先：close←last_price、change_pct←changePct/100，
 *       快照 pct 为百分数原值）；无快照用 enriched close。enriched 无当日行的
 *       标的跳过（不告警不补零）。direction 门 = 当日涨跌方向过滤
 *       （up=change_pct&gt;0 才触发 / down=&lt;0 / 其余不过滤，
 *       {@link MonitorEvaluate#directionGate}）；op=truth 恒 false（信号列未
 *       物化，票03 已声明）；</li>
 *   <li><b>strategy</b>：复用 ScreenerRunExe 同一构造路径（{@link ScreenerStage1Exe}
 *       初筛粗过滤 + {@link ScreenerMarketView} 窗口 + {@link BuiltinStrategy}
 *       评估，票06 golden 同源）对 scope 标的集跑策略；entry=当期新入场
 *       （hit∧score 门）/exit=当期出场（exit，评分门不适用——TSP
 *       test_strategy_score_range_filters_pool_and_buy_signals_but_not_sell_signals
 *       向量）；事件 diff 语义 = TSP 镜像（首轮只记基线不触发；buy_signal/
 *       pool_entry = 当期入场集 − 上期、sell_signal = 当期出场集 − 上期、
 *       pool_exit = 上期入场集 − 当期——<b>声明</b>：buy_signal 与 pool_entry
 *       同差集（TSP 两通道在本仓单一信号源下重合）、跨日重放/同根 K 线
 *       二次命中去重交给 cooldown（规则×标的×事件）粒度）；notify_events 过滤 +
 *       direction（entry/exit/both）门双保险；&gt;5 只合并批量事件不移植
 *       （每用户每轮事件上限承担防刷屏职责，声明）；不写 screener_runs 快照
 *       （逐 tick 落快照会污染用户选股历史，偏离 ScreenerRunExe 持久化面，
 *       声明）；</li>
 *   <li><b>date</b>：remind_date − lead_days ≤ 今日 ≤ remind_date（自然日窗口，
 *       TSP date_rule_in_window 镜像）触发一次；per-day cooldown 键
 *       （TSP _date_{today} 镜像）+ 规则 cooldown 双保险。</li>
 * </ul>
 *
 * <p><b>竞价落定专项轮</b>（与盘中轮共用求值路径，仅价格覆盖源不同——工单
 * 允许的简化）：竞价窗口内（{@link LadderOfficialExe#auctionWindowActive}）
 * 对 scope=symbols/all 的 <b>price</b> 规则用竞价快照（close←auction_price、
 * change_pct←auction_pct/100 或 pre_close 推导）做一轮评估；竞价数据未就绪
 * （3002/无密钥/窗口外）→ 跳过本轮留 {@link #status()} 痕。scope=watchlist_group
 * 的 price 规则不进竞价轮（竞价批量面按显式代码集设计，500 只上游批量上限）。
 * 竞价轮与主轮共享 cooldown（竞价命中后主轮同规则×标的在冷却窗内不重复告警）。
 *
 * <p><b>成本防护</b>：单轮数据面只装配一次全轮共享（enriched 窗口一次装载、
 * 条件树对共享行快照逐规则求值——非逐标的逐规则重算）；每用户启用规则数
 * 上限二次防护（app.monitor.max-rules-per-user）；每用户每轮发布事件上限
 * （app.monitor.max-events-per-user-per-tick，默认 20，超限截断 WARN 留痕，
 * 防 50 规则×全市场放大）；单规则异常 try/catch 隔离（WARN 留痕整轮继续）。
 *
 * <p><b>cooldown 存储</b>：进程内 {@code Map<ruleId|symbol|eventType, 上次触发
 * epoch ms>}（TSP _last_fire 同键构：键含事件类型，同股不同事件互不压制——
 * price/signal/date 族事件类型恒定退化为「规则×标的」粒度）；重启清空 =
 * 冷却重置（工单声明语义）；cooldown_seconds=0 恒触发。
 */
@Component
public class MonitorEngineExe implements QuoteTickListener, PipelineCompletionListener {

    private static final Logger log = LoggerFactory.getLogger(MonitorEngineExe.class);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> RULE_MAP = new TypeReference<>() {
    };

    /** 事件 source/type 词汇（TSP monitor.py 事件类型词汇镜像）。 */
    static final String TYPE_DATE_REMINDER = "date_reminder";
    static final String EVT_BUY_SIGNAL = "buy_signal";
    static final String EVT_SELL_SIGNAL = "sell_signal";
    static final String EVT_POOL_ENTRY = "pool_entry";
    static final String EVT_POOL_EXIT = "pool_exit";

    /** 竞价轮 scope=all 的代码集上限（上游竞价批量 100/批 × 5 批能力）。 */
    static final int AUCTION_MAX_CODES = 500;

    /** 每用户每轮发布事件上限默认值（防 50 规则×全市场的事件量放大）。 */
    public static final int DEFAULT_MAX_EVENTS_PER_USER_PER_TICK = 20;

    private final MonitorRuleRepository ruleRepository;
    private final UserRepository userRepository;
    private final WatchlistRepository watchlistRepository;
    private final ScreenerStage1Exe stage1Exe;
    private final ScreenerMarketView marketView;
    private final StrategyRegistry registry;
    private final SnapshotCache snapshotCache;
    private final LadderOfficialExe ladderOfficial;
    private final AlertEventPublisher publisher;
    private final ParquetEnrichedRepository enrichedRepository;
    private final Clock clock;
    private final boolean pipelineEnabled;
    private final int maxEventsPerUserPerTick;
    private final int maxRulesPerUser;

    /** cooldown 登记：ruleId|symbol|eventType → 上次触发 epoch ms（重启清空）。 */
    private final ConcurrentHashMap<String, Long> lastFireMs = new ConcurrentHashMap<>();
    /** 规则数上限 WARN 一次性去重（防持续超限用户每 tick 刷屏）。 */
    private final Set<Long> cappedUsersWarned = ConcurrentHashMap.newKeySet();
    /** 策略池基线：ruleId|strategyId → 上期入场/出场集（首轮仅记基线不触发）。 */
    private final ConcurrentHashMap<String, PoolState> strategyPools = new ConcurrentHashMap<>();

    private final AtomicLong tickCount = new AtomicLong();
    private final AtomicLong skippedTickCount = new AtomicLong();
    private final Object roundLock = new Object();
    private volatile long lastTickMs = -1;
    private volatile long lastPublishedMs = -1;
    private volatile long lastPublishCount = -1;
    private volatile String lastAuctionSkipReason;
    private volatile String lastPostMarketDate;
    private volatile String lastError;

    public MonitorEngineExe(MonitorRuleRepository ruleRepository,
                            UserRepository userRepository,
                            WatchlistRepository watchlistRepository,
                            ScreenerStage1Exe stage1Exe,
                            ScreenerMarketView marketView,
                            StrategyRegistry registry,
                            SnapshotCache snapshotCache,
                            LadderOfficialExe ladderOfficial,
                            AlertEventPublisher publisher,
                            ParquetEnrichedRepository enrichedRepository,
                            Clock clock,
                            @Value("${app.pipeline.enabled:true}") boolean pipelineEnabled,
                            @Value("${app.monitor.max-events-per-user-per-tick:"
                                    + DEFAULT_MAX_EVENTS_PER_USER_PER_TICK + "}") int maxEventsPerUserPerTick,
                            @Value("${app.monitor.max-rules-per-user:"
                                    + MonitorRuleExe.DEFAULT_MAX_RULES_PER_USER + "}") int maxRulesPerUser) {
        this.ruleRepository = ruleRepository;
        this.userRepository = userRepository;
        this.watchlistRepository = watchlistRepository;
        this.stage1Exe = stage1Exe;
        this.marketView = marketView;
        this.registry = registry;
        this.snapshotCache = snapshotCache;
        this.ladderOfficial = ladderOfficial;
        this.publisher = publisher;
        this.enrichedRepository = enrichedRepository;
        this.clock = clock;
        this.pipelineEnabled = pipelineEnabled;
        this.maxEventsPerUserPerTick = Math.max(1, maxEventsPerUserPerTick);
        this.maxRulesPerUser = Math.max(1, maxRulesPerUser);
    }

    // ─────────────────────────────────────────────── 驱动点

    /** 驱动点①：轮询节拍回调（竞价窗口内先竞价轮，后主轮）。 */
    @Override
    public void onQuoteTick() {
        if (!pipelineEnabled) {
            skippedTickCount.incrementAndGet();
            return;   // 离线演练 flags：引擎禁用（status 可查）
        }
        List<EventBudget> toPublish;
        synchronized (roundLock) {
            toPublish = runRound(false);
        }
        // 发布移出引擎锁（审查收口）：同步外推 webhook block 最长 10s/事件，
        // 持锁发布会卡住全局轮询节拍——锁内只做求值/预算/冷却登记（内存操作）
        toPublish.forEach(EventBudget::flush);
    }

    /** 驱动点②：管道完成回调（盘后管道 SUCCEEDED → date/日频族评估）。 */
    @Override
    public void onPipelineSucceeded(String jobName, LocalDate tradeDate) {
        if (!PostMarketPipeline.NAME.equals(jobName)) {
            return;
        }
        if (!pipelineEnabled) {
            skippedTickCount.incrementAndGet();
            return;
        }
        List<EventBudget> toPublish;
        synchronized (roundLock) {
            lastPostMarketDate = String.valueOf(tradeDate);
            toPublish = runRound(true);
        }
        toPublish.forEach(EventBudget::flush);
    }

    /**
     * 引擎状态（供未来 admin/观测端点）：enabled=管线总开关下的引擎门、
     * 轮次/跳过计数、冷却与策略池登记数、竞价轮跳过原因、最近发布量。
     */
    public Map<String, Object> status() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("enabled", pipelineEnabled);
        s.put("tick_count", tickCount.get());
        s.put("skipped_tick_count", skippedTickCount.get());
        s.put("last_tick_ms", lastTickMs);
        s.put("last_published_ms", lastPublishedMs);
        s.put("last_publish_count", lastPublishCount);
        s.put("cooldown_entries", lastFireMs.size());
        s.put("strategy_pool_entries", strategyPools.size());
        s.put("auction_skip_reason", lastAuctionSkipReason);
        s.put("post_market_date", lastPostMarketDate);
        s.put("max_events_per_user_per_tick", maxEventsPerUserPerTick);
        s.put("last_error", lastError);
        return s;
    }

    // ─────────────────────────────────────────────── 单轮编排

    /**
     * 单轮：读全部用户 enabled 规则 → per-user 上限二次防护 → 按类型分派 →
     * 单规则异常隔离。postMarket=true 时仅 date/日频族（盘后回调语义）。
     * 返回待发布预算（调用方在引擎锁外 flush——发布是 IO，不得持引擎锁）。
     */
    private List<EventBudget> runRound(boolean postMarket) {
        tickCount.incrementAndGet();
        lastTickMs = clock.millis();
        LocalDate today = cnToday();
        List<MonitorRuleRow> rows;
        try {
            rows = ruleRepository.enabledRulesForAllUsers();
        } catch (RuntimeException e) {
            lastError = truncate(e.getMessage());
            log.warn("monitor engine rule load failed (round skipped): {}", e.getMessage());
            return List.of();
        }
        if (rows.isEmpty()) {
            clearInactiveCooldowns(java.util.Set.of());
            return List.of();
        }
        Map<Long, List<Map<String, Object>>> byUser = groupByUser(rows);
        if (byUser.isEmpty()) {
            return List.of();
        }

        // 数据面一次装配全轮共享（成本防护：非逐规则重算）
        LocalDate asOf = enrichedRepository.latestPartitionDate();
        boolean needsBars = !postMarket && hasType(byUser, "price", "signal", "strategy");
        boolean needsDate = hasType(byUser, "date");
        if (!needsBars && !needsDate) {
            return List.of();
        }
        // enriched 未就绪：price/signal/strategy 无求值面；date 为纯日历照常评估
        boolean barsReady = !needsBars || asOf != null;
        Map<String, StrategyBarLike> bars = needsBars && barsReady ? dayBars(asOf) : Map.of();
        Map<String, SnapshotQuote> snapshots = snapshotIndex();

        // 预算每用户一个、每 tick 一个（竞价轮 + 主轮共享：配置语义 = 每 tick 上限）
        Map<Long, EventBudget> budgets = new LinkedHashMap<>();
        for (Map.Entry<Long, List<Map<String, Object>>> entry : byUser.entrySet()) {
            String username = usernameOf(entry.getKey());
            if (username == null) {
                log.warn("monitor engine skip rules of missing user {}", entry.getKey());
                continue;
            }
            budgets.put(entry.getKey(), new EventBudget(entry.getKey(), username));
        }

        Set<String> activeRuleIds = new LinkedHashSet<>();
        for (List<Map<String, Object>> rules : byUser.values()) {
            for (Map<String, Object> rule : rules) {
                activeRuleIds.add(String.valueOf(rule.get("id")));
            }
        }

        // 盘中轮：竞价窗口内的竞价落定专项轮（price 族 × 竞价价覆盖）
        if (!postMarket && barsReady && hasType(byUser, "price")) {
            runAuctionRound(byUser, budgets, today, asOf, bars, snapshots);
        }

        // scope=all 的初筛每轮装配一次、全规则共享（不跨 tick——当日分区可变）
        Stage1Cache sharedAllPool = null;
        if (!postMarket && barsReady && hasType(byUser, "strategy")
                && hasStrategyScopeAll(byUser)) {
            sharedAllPool = new Stage1Cache(asOf, stage1Exe.select(asOf, null));
        }

        Set<String> activePoolKeys = ConcurrentHashMap.newKeySet();
        boolean strategyEvaluated = false;
        for (Map.Entry<Long, List<Map<String, Object>>> entry : byUser.entrySet()) {
            EventBudget budget = budgets.get(entry.getKey());
            if (budget == null) {
                continue;
            }
            for (Map<String, Object> rule : entry.getValue()) {
                try {
                    switch (String.valueOf(rule.get("type"))) {
                        case "price", "signal" -> {
                            if (!postMarket && barsReady) {
                                evaluateThresholdRule(budget, rule, bars, snapshots,
                                        Map.<String, AuctionQuote>of(), asOf, false);
                            }
                        }
                        case "strategy" -> {
                            if (!postMarket && barsReady) {
                                strategyEvaluated = true;
                                evaluateStrategyRule(budget, rule, asOf, snapshots,
                                        activePoolKeys, sharedAllPool);
                            }
                        }
                        case "date" -> evaluateDateRule(budget, rule, today, snapshots);
                        default -> log.debug("monitor engine skip rule {} type={} (票06/缺口域)",
                                rule.get("id"), rule.get("type"));
                    }
                } catch (RuntimeException e) {
                    // 单规则异常隔离：该规则跳过留痕，整轮继续
                    lastError = truncate(String.valueOf(rule.get("id")) + ": " + e.getMessage());
                    log.warn("monitor rule evaluation failed (round continues): id={} err={}",
                            rule.get("id"), e.getMessage());
                }
            }
        }
        if (strategyEvaluated) {
            strategyPools.keySet().retainAll(activePoolKeys);   // 已消失规则的基线出清
        }
        clearInactiveCooldowns(activeRuleIds);   // 已删除规则的冷却残留出清（防无界增长）
        return new ArrayList<>(budgets.values());
    }

    /**
     * 冷却登记出清：键首段 = 规则 id（ID_RE 无竖线），本轮不在场的规则（已删除）
     * 其冷却键移除——否则同 id 删除重建继承旧冷却、且 Map 无界增长（审查收口）。
     */
    private void clearInactiveCooldowns(java.util.Set<String> activeRuleIds) {
        lastFireMs.keySet().removeIf(key -> {
            int cut = key.indexOf('|');
            return cut <= 0 || !activeRuleIds.contains(key.substring(0, cut));
        });
    }

    // ─────────────────────────────────────────────── price / signal

    /**
     * price/signal 求值：scope 解析 → 最新行快照（enriched bar + 价格覆盖）→
     * direction 门 → 条件树 → cooldown → 事件。
     * auctionRound=true（竞价专项轮）时仅对有竞价行情的标的用竞价价覆盖；
     * 主轮用盘中快照覆盖（无快照回落 enriched close）。
     */
    private void evaluateThresholdRule(EventBudget budget, Map<String, Object> rule,
                                       Map<String, StrategyBarLike> bars,
                                       Map<String, SnapshotQuote> snapshots,
                                       Map<String, AuctionQuote> auction, LocalDate asOf,
                                       boolean auctionRound) {
        List<Map<String, Object>> conditions = conditionsOf(rule);
        String logic = text(rule.get("logic"), "and");
        String type = text(rule.get("type"), "price");
        for (String symbol : resolveSymbols(rule, budget.userId, bars)) {
            StrategyBarLike bar = bars.get(symbol);
            if (bar == null) {
                continue;   // enriched 无当日行：跳过（不告警不补零）
            }
            Overlay overlay = auctionRound
                    ? auctionOverlay(auction.get(symbol))
                    : liveOverlay(snapshots.get(symbol));
            if (auctionRound && overlay == null) {
                continue;   // 竞价轮无该标的竞价行情：跳过（数据未就绪不造数）
            }
            MonitorEvaluate.NumberLookup row = rowLookup(bar, overlay);
            if (!MonitorEvaluate.directionGate(rule.get("direction"), row.get("change_pct"))) {
                continue;
            }
            if (!MonitorEvaluate.conditionsMet(conditions, logic, row)) {
                continue;
            }
            String cooldownKey = cooldownKey(rule, symbol, type);
            long now = clock.millis();
            if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                continue;
            }
            // 预算受理后才登记冷却（审查收口：被预算截断的事件不得进入冷却窗，
            // 否则条件持续满足时整个 cooldown 窗内零补发）
            if (budget.accept(thresholdEvent(rule, type, symbol, bar, overlay, snapshots, asOf))) {
                lastFireMs.put(cooldownKey, now);
            }
        }
    }

    /** price/signal 命中事件（TSP 事件键全集镜像；conditions/logic 随事件透传）。 */
    private Map<String, Object> thresholdEvent(Map<String, Object> rule, String type,
                                               String symbol, StrategyBarLike bar,
                                               Overlay overlay,
                                               Map<String, SnapshotQuote> snapshots,
                                               LocalDate asOf) {
        Double price = overlay != null && overlay.price() != null
                ? overlay.price() : nanToNull(bar, "close");
        Double changePct = overlay != null && overlay.changePct() != null
                ? overlay.changePct() : nanToNull(bar, "change_pct");
        SnapshotQuote snapshot = snapshots.get(symbol);
        String message = text(rule.get("message"), "");
        if (message.isEmpty()) {
            message = defaultThresholdMessage(rule, price, changePct);
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", clock.millis());
        event.put("rule_id", rule.get("id"));
        event.put("rule_name", rule.get("name"));
        event.put("strategy_id", null);
        event.put("source", type);
        event.put("type", type);
        event.put("symbol", symbol);
        // name：快照名优先，缺失回填 symbol（TSP _name_map 兜底同语义，不恒 null）
        event.put("name", snapshot != null && snapshot.name() != null ? snapshot.name() : symbol);
        event.put("message", message);
        event.put("price", price);
        event.put("change_pct", changePct);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", conditionsOf(rule));
        event.put("logic", text(rule.get("logic"), "and"));
        event.put("evaluated_as_of", asOf == null ? null : asOf.toString());
        return event;
    }

    /** 默认消息（TSP _default_message 镜像）：条件摘要 + 现价/涨跌幅尾串。 */
    static String defaultThresholdMessage(Map<String, Object> rule, Double price, Double changePct) {
        String logicWord = "or".equalsIgnoreCase(text(rule.get("logic"), "and")) ? "或" : "且";
        List<String> parts = new ArrayList<>();
        Object raw = rule.get("conditions");
        if (raw instanceof List<?> conditions) {
            for (Object item : conditions) {
                if (!(item instanceof Map<?, ?> condition)) {
                    continue;
                }
                String field = text(condition.get("field"), "");
                String label = MonitorRuleFields.labelOf(field);
                String op = text(condition.get("op"), "");
                if ("truth".equals(op)) {
                    parts.add(label);
                } else {
                    parts.add(label + op + condition.get("value"));
                }
            }
        }
        String conditionText = String.join(" " + logicWord + " ", parts);
        List<String> tail = new ArrayList<>();
        if (price != null) {
            tail.add("现价 " + price);
        }
        if (changePct != null) {
            tail.add(String.format(Locale.ROOT, "%+.1f%%", changePct * 100));
        }
        String tailText = String.join(" · ", tail);
        if (!conditionText.isEmpty() && !tailText.isEmpty()) {
            return conditionText + " · " + tailText;
        }
        return conditionText.isEmpty() ? (tailText.isEmpty() ? "监控触发" : tailText) : conditionText;
    }

    // ─────────────────────────────────────────────── strategy

    /**
     * strategy 求值（ScreenerRunExe 同路径）：初筛 → 窗口 → 策略评估 →
     * 入场/出场集 diff → notify_events × direction × cooldown → 事件。
     * 评分门只作用于入场侧（TSP 向量镜像）；评分缺失且配置了评分界 →
     * fail-closed 不入场（不补零臆造评分）。
     */
    private void evaluateStrategyRule(EventBudget budget, Map<String, Object> rule,
                                      LocalDate asOf, Map<String, SnapshotQuote> snapshots,
                                      Set<String> activePoolKeys, Stage1Cache sharedAllPool) {
        String strategyId = text(rule.get("strategy_id"), "");
        BuiltinStrategy strategy = registry.find(strategyId).orElse(null);
        if (strategy == null) {
            log.debug("monitor strategy rule {} unknown strategy {}, skip", rule.get("id"), strategyId);
            return;
        }
        StrategyParams params = StrategyParams.defaults(strategy.paramsSchema());
        String poolKey = rule.get("id") + "|" + strategyId;
        if (activePoolKeys != null) {
            activePoolKeys.add(poolKey);   // 规则在场即保基线（瞬时数据缺口不清基线——审查收口）
        }
        Collection<String> pool = resolveStrategyPool(rule, budget.userId);
        // 指定池为空（空组/组删/空 symbols）= fail-closed 空集，绝不退化全市场
        // （初筛 select 把空池等同 null=全市场，必须先门禁——审查 blocker 收口）
        String scope = text(rule.get("scope"), "symbols");
        if (!"all".equals(scope) && pool.isEmpty()) {
            return;
        }
        // scope=all 用轮内共享的初筛结果（runRound 装配一次；不跨 tick）
        com.cosine.stock.app.screener.ScreenerStage1Exe.Stage1Result stage1 =
                pool == null
                        ? (sharedAllPool != null ? sharedAllPool.result() : stage1Exe.select(asOf, null))
                        : stage1Exe.select(asOf, pool);
        if (!stage1.ready()) {
            return;
        }
        var windows = marketView.loadWindows(stage1.candidates().stream()
                .map(ScreenerStage1Exe.Candidate::symbol).toList(), stage1.asOf());
        List<StrategyWindow> aligned = new ArrayList<>();
        Map<String, com.cosine.stock.domain.strategy.StrategyBar> barBySymbol = new LinkedHashMap<>();
        for (ScreenerStage1Exe.Candidate candidate : stage1.candidates()) {
            var candidateBars = windows.get(candidate.symbol());
            if (candidateBars == null || candidateBars.isEmpty()) {
                continue;
            }
            StrategyWindow window = ScreenerMarketView.prefixWindow(candidate.symbol(),
                    candidateBars, stage1.asOf());
            if (!window.isEmpty() && window.latest().date().equals(stage1.asOf())) {
                aligned.add(window);
                barBySymbol.put(candidate.symbol(), window.latest());
            }
        }
        if (aligned.isEmpty()) {
            return;
        }
        Double scoreMin = number(rule.get("score_min"));
        Double scoreMax = number(rule.get("score_max"));
        boolean scoreGate = scoreMin != null || scoreMax != null;

        Set<String> entryCurrent = new LinkedHashSet<>();
        Set<String> exitCurrent = new LinkedHashSet<>();
        if (strategy instanceof CrossSectionalStrategy crossSectional) {
            List<StrategySignal> signals = crossSectional.evaluateCrossSection(aligned, params);
            for (int i = 0; i < aligned.size(); i++) {
                collectSignal(aligned.get(i).symbol(), signals.get(i), scoreGate,
                        scoreMin, scoreMax, entryCurrent, exitCurrent);
            }
        } else {
            for (StrategyWindow window : aligned) {
                collectSignal(window.symbol(), strategy.evaluate(window, params), scoreGate,
                        scoreMin, scoreMax, entryCurrent, exitCurrent);
            }
        }

        PoolState previous = strategyPools.put(poolKey, new PoolState(entryCurrent, exitCurrent,
                strategySignature(rule)));
        if (previous == null || !previous.signature().equals(strategySignature(rule))) {
            return;   // 首轮/语义编辑（TSP _rule_state_signature 镜像）：只记基线不触发
        }
        Set<String> entryFresh = diff(entryCurrent, previous.entry());
        Set<String> exitFresh = diff(exitCurrent, previous.exit());
        Set<String> poolExit = diff(previous.entry(), entryCurrent);

        emitStrategyEvents(budget, rule, strategyId, EVT_BUY_SIGNAL, entryFresh, true,
                barBySymbol, snapshots);
        emitStrategyEvents(budget, rule, strategyId, EVT_POOL_ENTRY, entryFresh, true,
                barBySymbol, snapshots);
        emitStrategyEvents(budget, rule, strategyId, EVT_SELL_SIGNAL, exitFresh, false,
                barBySymbol, snapshots);
        emitStrategyEvents(budget, rule, strategyId, EVT_POOL_EXIT, poolExit, false,
                barBySymbol, snapshots);
    }

    /** 单标的信号归集：入场侧套评分门（有界时评分缺失 fail-closed），出场侧不套。 */
    private static void collectSignal(String symbol, StrategySignal signal, boolean scoreGate,
                                      Double scoreMin, Double scoreMax,
                                      Set<String> entry, Set<String> exit) {
        if (signal == null) {
            return;
        }
        if (signal.hit()) {
            boolean scoreOk = true;
            if (scoreGate) {
                Double score = signal.score();
                scoreOk = score != null
                        && (scoreMin == null || score >= scoreMin)
                        && (scoreMax == null || score <= scoreMax);
            }
            if (scoreOk) {
                entry.add(symbol);
            }
        }
        if (signal.exit()) {
            exit.add(symbol);
        }
    }

    /** 策略事件发射：notify_events 过滤 → direction 门 → cooldown → 事件。 */
    private void emitStrategyEvents(EventBudget budget, Map<String, Object> rule,
                                    String strategyId, String eventType, Set<String> symbols,
                                    boolean entrySide,
                                    Map<String, com.cosine.stock.domain.strategy.StrategyBar> bars,
                                    Map<String, SnapshotQuote> snapshots) {
        Object notifyEvents = rule.get("notify_events");
        if (!(notifyEvents instanceof List<?> events) || !events.contains(eventType)) {
            return;
        }
        if (!MonitorEvaluate.strategyDirectionAllows(rule.get("direction"), entrySide)) {
            return;
        }
        List<String> sorted = new ArrayList<>(symbols);
        java.util.Collections.sort(sorted);
        for (String symbol : sorted) {
            String cooldownKey = cooldownKey(rule, symbol, eventType);
            long now = clock.millis();
            if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                continue;
            }
            if (budget.accept(strategyEvent(rule, strategyId, eventType, symbol, bars, snapshots))) {
                lastFireMs.put(cooldownKey, now);
            }
        }
    }

    /** 策略事件（TSP 事件键镜像：strategy_id 携带、conditions/logic 置空/and）。 */
    private Map<String, Object> strategyEvent(Map<String, Object> rule, String strategyId,
                                              String eventType, String symbol,
                                              Map<String, com.cosine.stock.domain.strategy.StrategyBar> bars,
                                              Map<String, SnapshotQuote> snapshots) {
        String action = switch (eventType) {
            case EVT_BUY_SIGNAL -> "买入信号";
            case EVT_SELL_SIGNAL -> "卖出信号";
            case EVT_POOL_ENTRY -> "进入选股结果";
            case EVT_POOL_EXIT -> "移出选股结果";
            default -> "事件";
        };
        SnapshotQuote snapshot = snapshots.get(symbol);
        var bar = bars.get(symbol);
        Double price = snapshot != null && snapshot.lastPrice() != null
                ? snapshot.lastPrice()
                : (bar == null ? null : bar.close());
        Double changePct = snapshot != null && snapshot.changePct() != null
                ? snapshot.changePct() / 100.0
                : (bar == null ? null : bar.changePct());
        String message = text(rule.get("message"), "");
        if (message.isEmpty()) {
            String strategyName = registry.find(strategyId)
                    .map(BuiltinStrategy::name).orElse(strategyId);
            String pctText = changePct == null ? ""
                    : String.format(Locale.ROOT, " %+.1f%%", changePct * 100);
            message = "策略「" + strategyName + "」" + action + " " + symbol + pctText;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", clock.millis());
        event.put("rule_id", rule.get("id"));
        event.put("rule_name", rule.get("name"));
        event.put("strategy_id", strategyId);
        event.put("source", "strategy");
        event.put("type", eventType);
        event.put("symbol", symbol);
        event.put("name", snapshot != null && snapshot.name() != null ? snapshot.name() : symbol);
        event.put("message", message);
        event.put("price", price);
        event.put("change_pct", changePct);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", new ArrayList<>());
        event.put("logic", "and");
        return event;
    }

    // ─────────────────────────────────────────────── date

    /** date 求值：自然日窗口 + per-day cooldown 键（TSP 镜像），盘中/盘后轮都检查。 */
    private void evaluateDateRule(EventBudget budget, Map<String, Object> rule, LocalDate today,
                                  Map<String, SnapshotQuote> snapshots) {
        Object remind = rule.get("remind_date");
        if (!MonitorEvaluate.dateInWindow(remind, rule.get("lead_days"), today)) {
            return;
        }
        String todayIso = today.toString();
        String cooldownKey = rule.get("id") + "|_date_" + todayIso + "|date";
        long now = clock.millis();
        if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                rule.get("cooldown_seconds"))) {
            return;
        }

        List<String> symbols = new ArrayList<>();
        if (rule.get("symbols") instanceof List<?> raw) {
            for (Object item : raw) {
                String symbol = text(item, "");
                if (!symbol.isEmpty()) {
                    symbols.add(symbol);
                }
            }
        }
        LocalDate remindDate = parseDate(remind);
        long remainDays = remindDate == null ? 0 : java.time.temporal.ChronoUnit.DAYS.between(today, remindDate);
        String message = text(rule.get("message"), "");
        if (message.isEmpty()) {
            message = "日期提醒 · " + todayIso;
        }
        message += remainDays <= 0 ? " · 今日到期" : " · " + remainDays + "天后到期";
        if (symbols.size() > 1) {
            String shown = String.join("、", symbols.subList(0, Math.min(3, symbols.size())))
                    + (symbols.size() > 3 ? "等" : "");
            message += " · " + shown;
        }
        String single = symbols.size() == 1 ? symbols.get(0) : "";
        SnapshotQuote singleSnapshot = single.isEmpty() ? null : snapshots.get(single);

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", now);
        event.put("rule_id", rule.get("id"));
        event.put("rule_name", rule.get("name"));
        event.put("strategy_id", null);
        event.put("source", "date");
        event.put("type", TYPE_DATE_REMINDER);
        event.put("symbol", single);
        event.put("name", singleSnapshot == null ? null : singleSnapshot.name());
        event.put("message", message);
        event.put("price", null);
        event.put("change_pct", null);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", new ArrayList<>());
        event.put("logic", "and");
        if (budget.accept(event)) {
            lastFireMs.put(cooldownKey, now);
        }
    }

    // ─────────────────────────────────────────────── 竞价专项轮

    /**
     * 竞价落定专项轮：窗口内对 scope=symbols/all 的 price 规则用竞价价评估
     * （共用求值路径，仅覆盖源不同）。未就绪 → 跳过整轮留痕。预算与主轮共享
     * （每 tick 上限语义）。
     */
    private void runAuctionRound(Map<Long, List<Map<String, Object>>> byUser,
                                 Map<Long, EventBudget> budgets, LocalDate today,
                                 LocalDate asOf, Map<String, StrategyBarLike> bars,
                                 Map<String, SnapshotQuote> snapshots) {
        if (!ladderOfficial.auctionWindowActive(today)) {
            return;
        }
        Set<String> codes = new LinkedHashSet<>();
        for (List<Map<String, Object>> rules : byUser.values()) {
            for (Map<String, Object> rule : rules) {
                if (!"price".equals(rule.get("type"))) {
                    continue;
                }
                if ("symbols".equals(rule.get("scope"))) {
                    codes.addAll(normalizedSymbols(symbolsOf(rule)));
                } else if ("all".equals(rule.get("scope"))) {
                    codes.addAll(bars.keySet().stream().limit(AUCTION_MAX_CODES).toList());
                }
            }
        }
        if (codes.isEmpty()) {
            return;
        }
        var fetched = ladderOfficial.auction(today, new ArrayList<>(codes));
        if (fetched.isEmpty()) {
            lastAuctionSkipReason = "竞价数据未就绪 (3002/无密钥/批量面缺失), 竞价轮跳过 @ "
                    + clock.millis();
            log.info("auction evaluation round skipped (data not ready)");
            return;
        }
        lastAuctionSkipReason = null;   // 竞价就绪：清掉历史跳过留痕（status 语义=「最近一轮」）
        Map<String, AuctionQuote> auction = new LinkedHashMap<>();
        for (AuctionQuote quote : fetched.get()) {
            if (quote.thscode() != null) {
                auction.put(quote.thscode(), quote);
            }
        }
        for (Map.Entry<Long, List<Map<String, Object>>> entry : byUser.entrySet()) {
            EventBudget budget = budgets.get(entry.getKey());
            if (budget == null) {
                continue;
            }
            for (Map<String, Object> rule : entry.getValue()) {
                if (!"price".equals(rule.get("type"))) {
                    continue;
                }
                try {
                    evaluateThresholdRule(budget, rule, bars, snapshots, auction, asOf, true);
                } catch (RuntimeException e) {
                    log.warn("auction round rule evaluation failed (round continues): id={} err={}",
                            rule.get("id"), e.getMessage());
                }
            }
        }
    }

    // ─────────────────────────────────────────────── scope 解析

    /**
     * scope 三态解析（price/signal 面返回评估标的序）：symbols 精确、all= enriched
     * 当日全量 bars（内存聚合，工单明示可接受）、watchlist_group=分组成员展开
     * （空组=空集、组删=fail-closed 空集——绝不退化全市场）。
     */
    private List<String> resolveSymbols(Map<String, Object> rule, long userId,
                                        Map<String, StrategyBarLike> bars) {
        return switch (text(rule.get("scope"), "symbols")) {
            case "symbols" -> normalizedSymbols(symbolsOf(rule));
            case "all" -> bars.keySet().stream().sorted().toList();
            case "watchlist_group" -> groupMembers(userId, parseGroupId(rule.get("group_id")));
            default -> List.of();   // sector 等：无求值面（票03 runtime_warning 已声明）
        };
    }

    /** strategy 面的 scope 解析：返回初筛池（null = 全市场，交初筛粗过滤防全表扫）。 */
    private Collection<String> resolveStrategyPool(Map<String, Object> rule, long userId) {
        return switch (text(rule.get("scope"), "symbols")) {
            case "symbols" -> normalizedSymbols(symbolsOf(rule));
            case "all" -> null;
            case "watchlist_group" -> groupMembers(userId, parseGroupId(rule.get("group_id")));
            default -> List.of();
        };
    }

    /** 分组成员展开：组不存在/空组 → 空集（fail-closed）。 */
    private List<String> groupMembers(long userId, Long groupId) {
        if (groupId == null) {
            return List.of();
        }
        LinkedHashSet<String> members = new LinkedHashSet<>();
        for (WatchlistRepository.ItemRow item : watchlistRepository.items(userId)) {
            if (item.groupIds() != null && item.groupIds().contains(groupId)) {
                members.add(item.symbol());
            }
        }
        return new ArrayList<>(members);
    }

    // ─────────────────────────────────────────────── 行快照装配

    /**
     * enriched 最新日 bar（asOf 当日有行的标的；LadderDevExe.dayBars 同一构造路径）。
     * 每轮至多装配一次、轮内全规则共享（runRound 传参）——<b>不跨 tick 缓存</b>：
     * 当日分区在盘后管道/补种下可变，跨 tick 缓存会吞掉新数据（审查修复回退）。
     */
    private Map<String, StrategyBarLike> dayBars(LocalDate asOf) {
        Map<String, List<com.cosine.stock.domain.strategy.StrategyBar>> windows =
                marketView.loadAllWindows(asOf);
        Map<String, StrategyBarLike> bars = new TreeMap<>();
        for (Map.Entry<String, List<com.cosine.stock.domain.strategy.StrategyBar>> entry
                : windows.entrySet()) {
            StrategyWindow window = ScreenerMarketView.prefixWindow(entry.getKey(),
                    entry.getValue(), asOf);
            if (!window.isEmpty() && window.latest().date().equals(asOf)) {
                bars.put(entry.getKey(), new StrategyBarLike(window.latest()));
            }
        }
        return bars;
    }

    /** 行快照取数：白名单列走 enriched bar；close/change_pct 有覆盖源时用覆盖值。 */
    private static MonitorEvaluate.NumberLookup rowLookup(StrategyBarLike bar, Overlay overlay) {
        return field -> {
            if (overlay != null) {
                if ("close".equals(field) && overlay.price() != null) {
                    return overlay.price();
                }
                if ("change_pct".equals(field) && overlay.changePct() != null) {
                    return overlay.changePct();
                }
            }
            return bar.value(field);
        };
    }

    /** 盘中价格覆盖：快照 last_price（价）+ change_pct/100（快照 pct 为百分数原值）。 */
    private static Overlay liveOverlay(SnapshotQuote snapshot) {
        if (snapshot == null) {
            return Overlay.NONE;
        }
        Double price = snapshot.lastPrice();
        Double change = snapshot.changePct() == null ? null : snapshot.changePct() / 100.0;
        return new Overlay(price, change);
    }

    /** 竞价价格覆盖：auction_price + auction_pct/100（缺失由 pre_close 推导）。 */
    private static Overlay auctionOverlay(AuctionQuote quote) {
        if (quote == null) {
            return null;   // 竞价轮：无该标的竞价行情 → 调用方跳过（不造数）
        }
        Double price = quote.auctionPrice();
        Double change = quote.auctionPct() == null ? null : quote.auctionPct() / 100.0;
        if (change == null && price != null && quote.preClosePrice() != null
                && quote.preClosePrice() != 0.0) {
            change = (price - quote.preClosePrice()) / quote.preClosePrice();
        }
        return new Overlay(price, change);
    }

    /** 行快照（enriched bar 的白名单列取数；NaN≡null 语义在 NumberLookup 契约内）。 */
    record StrategyBarLike(com.cosine.stock.domain.strategy.StrategyBar bar) {

        double value(String field) {
            try {
                return ScreenerFields.value(bar, field);
            } catch (IllegalArgumentException e) {
                return Double.NaN;   // 未知列 fail-closed（保存面白名单已拦截，防御性兜底）
            }
        }

        Double close() {
            double v = value("close");
            return Double.isNaN(v) ? null : v;
        }

        Double changePct() {
            double v = value("change_pct");
            return Double.isNaN(v) ? null : v;
        }
    }

    /** 价格覆盖源（live 快照 / 竞价快照）；NONE = 无覆盖（纯 enriched 行）。 */
    record Overlay(Double price, Double changePct) {

        static final Overlay NONE = new Overlay(null, null);
    }

    // ─────────────────────────────────────────────── 预算 / 规则分组 / 状态

    /**
     * 每用户每 tick 事件预算（竞价轮 + 主轮共享）：accept 在引擎锁内调用
     * （预算判定 + 暂存，超限截断返回 false）；flush 在引擎锁外调用（发布是
     * 同步 IO——webhook block 最长 10s/事件，不得持引擎锁，审查收口）。
     */
    private final class EventBudget {

        private final long userId;
        private final String username;
        private int accepted;
        private boolean warned;
        private final List<Map<String, Object>> pending = new ArrayList<>();

        EventBudget(long userId, String username) {
            this.userId = userId;
            this.username = username;
        }

        /** 锁内：预算内受理并暂存（受理=true 是冷却登记的依据），超限截断。 */
        boolean accept(Map<String, Object> event) {
            if (accepted >= maxEventsPerUserPerTick) {
                if (!warned) {
                    warned = true;
                    log.warn("monitor engine event cap reached (truncating this tick): "
                            + "user={} cap={} rule={}", userId, maxEventsPerUserPerTick,
                            event.get("rule_id"));
                }
                return false;
            }
            accepted++;
            pending.add(event);
            return true;
        }

        /** 锁外：逐事件发布（任一失败不中断后续——失败语义见 AlertEventPublisher）。 */
        void flush() {
            for (Map<String, Object> event : pending) {
                publisher.publish(userId, username, event);
                lastPublishedMs = clock.millis();
                lastPublishCount = accepted;
            }
        }
    }

    /** scope=all 初筛的轮内共享（由 runRound 装配一次传入，不跨 tick）。 */
    private record Stage1Cache(LocalDate asOf,
                               com.cosine.stock.app.screener.ScreenerStage1Exe.Stage1Result result) {
    }

    /** 策略池基线（入场/出场两通道的上期集合 + 语义签名——语义编辑重置基线）。 */
    private record PoolState(Set<String> entry, Set<String> exit, String signature) {
    }

    /**
     * 语义签名（TSP _rule_state_signature 镜像）：类型/策略/评分界/scope/标的/
     * 方向/通知事件任一变化 → 基线重置（防「score_min 70→90 后批量误报移出」）；
     * message 等展示字段不在签名内（编辑不重置，TSP 向量同语义）。
     */
    private static String strategySignature(Map<String, Object> rule) {
        return rule.get("type") + "|" + rule.get("strategy_id") + "|" + rule.get("score_min")
                + "|" + rule.get("score_max") + "|" + rule.get("scope") + "|" + rule.get("symbols")
                + "|" + rule.get("direction") + "|" + rule.get("notify_events");
    }

    /** 规则分组（per-user 上限二次防护：超限截断评估 + WARN）。 */
    private Map<Long, List<Map<String, Object>>> groupByUser(List<MonitorRuleRow> rows) {
        Map<Long, List<Map<String, Object>>> byUser = new LinkedHashMap<>();
        for (MonitorRuleRow row : rows) {
            List<Map<String, Object>> rules = byUser.computeIfAbsent(row.userId(),
                    id -> new ArrayList<>());
            if (rules.size() >= maxRulesPerUser) {
                if (cappedUsersWarned.add(row.userId())) {
                    log.warn("monitor engine per-user rule cap reached (evaluating first {}): "
                            + "user={}", maxRulesPerUser, row.userId());
                }
                continue;
            }
            try {
                rules.add(JSON.readValue(row.ruleJson(), RULE_MAP));
            } catch (Exception e) {
                lastError = truncate("rule json parse: " + row.id());
                log.warn("monitor rule json parse failed (rule skipped): id={} err={}",
                        row.id(), e.getMessage());
            }
        }
        return byUser;
    }

    private boolean hasType(Map<Long, List<Map<String, Object>>> byUser, String... types) {
        Set<String> wanted = Set.of(types);
        for (List<Map<String, Object>> rules : byUser.values()) {
            for (Map<String, Object> rule : rules) {
                if (wanted.contains(rule.get("type"))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 是否存在 scope=all 的 strategy 规则（决定是否装配共享初筛）。 */
    private static boolean hasStrategyScopeAll(Map<Long, List<Map<String, Object>>> byUser) {
        for (List<Map<String, Object>> rules : byUser.values()) {
            for (Map<String, Object> rule : rules) {
                if ("strategy".equals(rule.get("type")) && "all".equals(rule.get("scope"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private String usernameOf(long userId) {
        return userRepository.findById(userId)
                .map(UserEntity::getUsername)
                .orElse(null);
    }

    // ─────────────────────────────────────────────── 辅助

    private static String cooldownKey(Map<String, Object> rule, String symbol, Object eventType) {
        return rule.get("id") + "|" + symbol + "|" + eventType;
    }

    private static Set<String> diff(Set<String> current, Set<String> previous) {
        Set<String> out = new LinkedHashSet<>(current);
        out.removeAll(previous);
        return out;
    }

    /** group_id 解析（MonitorRuleExe 同语义）：数字串 → Long，其余 null（空集）。 */
    private static Long parseGroupId(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static List<String> symbolsOf(Map<String, Object> rule) {
        List<String> out = new ArrayList<>();
        if (rule.get("symbols") instanceof List<?> raw) {
            for (Object item : raw) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item));
                }
            }
        }
        return out;
    }

    /** thscode 规范形归一（非法代码剔除——不拖垮整集，与初筛池归一同语义）。 */
    private static List<String> normalizedSymbols(List<String> raw) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String symbol : raw) {
            try {
                out.add(Thscode.normalize(symbol));
            } catch (IllegalArgumentException ignored) {
                out.add(symbol);   // 规范化失败原样保留（与 enriched bar 键直接匹配）
            }
        }
        return new ArrayList<>(out);
    }

    private static List<Map<String, Object>> conditionsOf(Map<String, Object> rule) {
        if (rule.get("conditions") instanceof List<?> raw) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : raw) {
                if (item instanceof Map<?, ?> condition) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> copy = (Map<String, Object>) condition;
                    out.add(copy);
                }
            }
            return out;
        }
        return List.of();
    }

    private Map<String, SnapshotQuote> snapshotIndex() {
        Map<String, SnapshotQuote> index = new TreeMap<>();
        for (SnapshotQuote quote : snapshotCache.values()) {
            index.put(quote.symbol(), quote);
        }
        return index;
    }

    private static Double nanToNull(StrategyBarLike bar, String field) {
        double v = bar.value(field);
        return Double.isNaN(v) ? null : v;
    }

    private static Double number(Object raw) {
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            return Double.isFinite(v) ? v : null;
        }
        return null;
    }

    private static LocalDate parseDate(Object raw) {
        String text = text(raw, "");
        if (text.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String text(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? fallback : text;
    }

    private static String truncate(String message) {
        // 控制字符净化（对照 WebhookNotifyGateway.safeError：Jackson 错误片段可能
        // 携用户规则 JSON 内容）+ 截断
        String safe = message == null ? "" : message.replaceAll("[\\p{Cntrl}]", " ");
        return safe.length() <= 200 ? safe : safe.substring(0, 200);
    }

    private LocalDate cnToday() {
        return ZonedDateTime.now(clock).withZoneSameInstant(
                com.cosine.stock.domain.market.MarketSessions.CN_TZ).toLocalDate();
    }
}
