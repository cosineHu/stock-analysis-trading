package com.cosine.stock.app.monitor;

import com.cosine.stock.app.pipeline.PipelineCompletionListener;
import com.cosine.stock.app.pipeline.PostMarketPipeline;
import com.cosine.stock.app.realtime.QuoteTickListener;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.screener.LadderOfficialExe;
import com.cosine.stock.app.screener.ScreenerFields;
import com.cosine.stock.app.screener.ScreenerLadderAssembler;
import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.app.screener.ScreenerStage1Exe;
import com.cosine.stock.domain.indicator.MarketIndicators;
import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.market.LimitUpPoolEntry;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.backtest.CustomSignalLookup;
import com.cosine.stock.domain.monitor.AbnormalMoves;
import com.cosine.stock.domain.signal.EntryOverlay;
import com.cosine.stock.domain.signal.SignalConditionEvaluator;
import com.cosine.stock.domain.monitor.Lots;
import com.cosine.stock.domain.monitor.MonitorEvaluate;
import com.cosine.stock.domain.monitor.MonitorRuleFields;
import com.cosine.stock.domain.monitor.VolumeDeltaWindows;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import com.cosine.stock.infrastructure.storage.monitor.LotRepository;
import com.cosine.stock.infrastructure.storage.monitor.LotRepository.LotRow;
import com.cosine.stock.infrastructure.storage.monitor.MonitorRuleRepository;
import com.cosine.stock.infrastructure.storage.monitor.MonitorRuleRepository.MonitorRuleRow;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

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
 * <p><b>票05 四类型求值</b>（price/signal/strategy/date，票06 扩展其余四类型）：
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
 * <p><b>票06 四类型求值</b>（本票接入，sector 仍为缺口域——skip 留 debug 痕，
 * 票03 runtime_warning 已声明不重复）：
 * <ul>
 *   <li><b>ladder</b>：封单数据面 = 票02 {@link LadderOfficialExe} 官方涨停池
 *       （seal_money 元官方值；sealed_vol 比较值 = seal_money/(last_price×100)
 *       推导，LadderDevExe 同一官方量价算术）；官方池缺失（无密钥/3002/网络）
 *       → 本地连板回退（无封单口径 → 恒不触发，fail-closed 不冒充）；
 *       direction=down（翘板）无跌停封单源恒不触发（LadderDevExe 同门禁）；
 *       命中 = 封单值 &gt; 0 且 ≤ threshold（TSP 「封单走弱」报警）；
 *       boards（梯队深度）随事件透传（continue_day_cnt 官方值）；
 *       <b>竞价落定轮</b>（{@link #runAuctionRound} 扩展）：窗口内触板标的
 *       （竞价价触及理论涨停价 ±0.005 元，{@code ScreenerLadderAssembler}
 *       竞价 pending 行同口径）以 auction_unmatched（未匹配量，手）为竞价封单
 *       口径求值；竞价数据未就绪跳过整轮留痕；与主轮共享 cooldown 防连续轮重复；</li>
 *   <li><b>volume_delta</b>：盘中窗口量变——引擎每轮从轮询快照差分累积窗口序列
 *       （domain {@link VolumeDeltaWindows}：TSP quote_service _update_volume_delta
 *       状态机逐条镜像——首轮/跨日/非连续竞价/开盘保护/量重置均不产差值、prev
 *       恒更新；序列按 16 分钟保留修剪，<b>内存上界</b> = 每标的 ⌈16min/轮询间隔⌉
 *       条差值 + 同量级价格采样，仅快照池标的）；窗口 = window_minutes
 *       （1/3/5/10/15，非法回退 5）；窗口和 ≥ threshold_volume/threshold_amount
 *       触发（TSP 仅放量语义，无缩量触发面，direction 不参与——声明）；
 *       basic_filter 粗过滤（price_min/max=快照 last_price、amount_min=快照
 *       amount、exclude_st=快照 name；market_cap/float_cap 族需股本源——快照
 *       无 total_shares/float_shares，该项整体不可评估按 TSP「字段缺失该项跳过」
 *       略过并 debug 留痕，声明）；&gt;5 只命中合并批量事件（TSP 镜像，键
 *       _volume_delta_batch）；<b>引擎重启后窗口序列冷启动：序列不足（窗口内无
 *       差分）→ 跳过该类型评估</b>（工单声明语义）；</li>
 *   <li><b>market</b>：消费 M2-05 市场指标产物（{@link ParquetMarketIndicatorsRepository}
 *       readLatest，宽度/温度计/集中度/活跃指数 8 列 = MonitorRuleFields market_*
 *       白名单扩面）；产物可用 → 对「市场行」求值条件树（一规则至多一事件）；
 *       产物缺失（盘后管道未产出）→ 该规则跳过 + 读取面动态 runtime_warning
 *       （{@link MonitorRuleExe#MARKET_PRODUCT_WARNING}，动态检查在 app 层——
 *       domain 纯函数无产物访问）；</li>
 *   <li><b>abnormal</b>：异动检测 domain 纯函数（{@link AbnormalMoves}，TSP
 *       abnormal_moves.py 移植）——日频窗口族（3d/10d/30d 累计涨跌幅，近似口径：
 *       无基准指数扣减，指数日频面未接线，声明）+ 六类标签（LIMIT_UP/LIMIT_DOWN
 *       日频涨跌停 + SHARP_RISE/SHARP_FALL 盘中窗口幅度 + RAPID_RALLY/
 *       RAPID_DECLINE 盘中相邻采样速度，快照序列驱动）；规则求值 = TSP
 *       _evaluate_abnormal_rule 镜像：abnormal_window 过滤（any 取接近度最高窗口）
 *       × direction 门 × closeness ≥ threshold_pct/100，<b>边缘触发</b>
 *       （False→True 跳变才告警，首轮观测不触发；跌出视野置 False 不删除——
 *       回升可再触发）；labels 随事件透传（abnormal_labels ext 键）。</li>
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
 * <p><b>票08 lots 联动</b>：每轮从 lots 表现读激活批次（{@link LotRepository}
 * lotsForAllUsers，无跨 tick 缓存）→ {@link Lots#priceRule}/{@link Lots#dateRule}
 * 派生<b>虚拟内部规则</b>（id {@code lot_{批次id}_p/_d}，不进 monitor_rules 表）
 * 注入既有 price/date 求值路径——lot 增删改下一轮即反映、删除即撤销；到价命中
 * 独立事件组装（source='lot'、type 止盈到位/止损预警、ext lot_id/target_price/
 * stop_price，{@link #evaluateLotPriceRule}），到期命中复用 date 路径（source='lot'、
 * type 到期提醒、ext lot_id）；per-lot cooldown 键 ruleId 位 = lot id；不进竞价轮。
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
    /** 票06 事件词汇（TSP _evaluate_volume_delta/_evaluate_abnormal_rule/_evaluate_ladder 镜像）。 */
    static final String EVT_LADDER = "ladder";
    static final String EVT_VOLUME_DELTA = "volume_delta";
    static final String EVT_MARKET = "market";
    static final String EVT_ABNORMAL_UP = "abnormal_up";
    static final String EVT_ABNORMAL_DOWN = "abnormal_down";
    /** 票08 lot 事件词汇（工单：source='lot' + 中文 type；TSP lot 派生规则为普通
     * price/date 规则无专属词汇，本仓按工单词汇自定并声明）。 */
    static final String EVT_LOT_TARGET = "止盈到位";
    static final String EVT_LOT_STOP = "止损预警";
    static final String EVT_LOT_DATE = "到期提醒";
    /** volume_delta 批量事件键（TSP _volume_delta_batch 镜像；>5 只命中合并防刷屏）。 */
    static final String VD_BATCH_KEY = "_volume_delta_batch";
    /** market 行的 cooldown 键标的段（市场行无标的身份）。 */
    static final String MARKET_ROW_KEY = "_market";

    /** 竞价轮 scope=all 的代码集上限（上游竞价批量 100/批 × 5 批能力）。 */
    static final int AUCTION_MAX_CODES = 500;

    /** 每用户每轮发布事件上限默认值（防 50 规则×全市场的事件量放大）。 */
    public static final int DEFAULT_MAX_EVENTS_PER_USER_PER_TICK = 20;

    /** volume_delta 批量合并阈值（TSP 同值：>5 只合并为一条批量事件）。 */
    static final int VD_BATCH_THRESHOLD = 5;

    /** abnormal 日频窗口收盘序列长度上限（30d 窗口需求 = 31 根收盘）。 */
    static final int ABNORMAL_MAX_CLOSES = 31;

    /** abnormal 盘中形态默认阈值（本仓定义口径，见 {@link AbnormalMoves} javadoc）。 */
    static final double ABNORMAL_SHARP_PCT = 0.05;
    static final double ABNORMAL_RAPID_PCT = 0.03;

    private final MonitorRuleRepository ruleRepository;
    private final LotRepository lotRepository;
    private final UserRepository userRepository;
    private final WatchlistRepository watchlistRepository;
    private final ScreenerStage1Exe stage1Exe;
    private final ScreenerMarketView marketView;
    private final StrategyRegistry registry;
    private final SnapshotCache snapshotCache;
    private final LadderOfficialExe ladderOfficial;
    private final AlertEventPublisher publisher;
    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetMarketIndicatorsRepository marketIndicatorRepository;
    /** M148 翻面：instruments 维表（声明限价 as_of 匹配日优先于参考价现算）。 */
    private final com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository instruments;
    private final com.cosine.stock.app.strategy.CustomSignalLibrary signalLibrary;
    /** M138：规则属主覆盖档（overlay_filter 前置解析；monitor 首个用户覆盖消费面）。 */
    private final com.cosine.stock.app.strategy.StrategyConfigExe configExe;
    /** M140：扩展列评估截面（overlay_filter 扩展列条件的值源；白名单供应点）。 */
    private final com.cosine.stock.app.market.executor.ExtEvaluationContext extContext;
    private final Clock clock;
    private final boolean pipelineEnabled;
    private final int maxEventsPerUserPerTick;
    private final int maxRulesPerUser;

    /** cooldown 登记：ruleId|symbol|eventType → 上次触发 epoch ms（重启清空）。 */
    private final ConcurrentHashMap<String, Long> lastFireMs = new ConcurrentHashMap<>();
    /** 规则数上限 WARN 一次性去重（防持续超限用户每 tick 刷屏）。 */
    private final Set<Long> cappedUsersWarned = ConcurrentHashMap.newKeySet();
    /** 上一轮 lot 派生规则 id 集（lot 读失败轮沿用——冷却不因瞬时读失败被误清）。 */
    private volatile Set<String> lastLotRuleIds = Set.of();
    /** 策略池基线：ruleId|strategyId → 上期入场/出场集（首轮仅记基线不触发）。 */
    private final PoolDiffState strategyPools = new PoolDiffState();

    /**
     * 盘中快照滚动序列（票06，进程内、重启清空 = 冷启动）：每标的差分状态 +
     * 窗口差值序列（volume_delta 求值面）+ 价格采样序列（abnormal 盘中标签面）。
     * 序列按 {@link VolumeDeltaWindows#SERIES_RETENTION_MS} 修剪（内存上界见
     * domain javadoc）；标的跌出快照池 1 小时后整条出清。
     */
    private final ConcurrentHashMap<String, SymbolSeries> volumeSeries = new ConcurrentHashMap<>();
    /** abnormal 边缘触发状态（TSP _abnormal_condition_state 镜像）：ruleId|symbol → 上轮条件值。 */
    private final ConcurrentHashMap<String, Boolean> abnormalStates = new ConcurrentHashMap<>();

    private final AtomicLong tickCount = new AtomicLong();
    private final AtomicLong skippedTickCount = new AtomicLong();
    private final Object roundLock = new Object();
    private volatile long lastTickMs = -1;
    private volatile long lastPublishedMs = -1;
    private volatile long lastPublishCount = -1;
    private volatile String lastAuctionSkipReason;
    private volatile String lastMarketSkipReason;
    private volatile String lastPostMarketDate;
    private volatile String lastError;

    public MonitorEngineExe(MonitorRuleRepository ruleRepository,
                            LotRepository lotRepository,
                            com.cosine.stock.infrastructure.storage.user.UserRepository userRepository,
                            WatchlistRepository watchlistRepository,
                            com.cosine.stock.app.screener.ScreenerStage1Exe stage1Exe,
                            ScreenerMarketView marketView,
                            StrategyRegistry registry,
                            SnapshotCache snapshotCache,
                            LadderOfficialExe ladderOfficial,
                            AlertEventPublisher publisher,
                            ParquetEnrichedRepository enrichedRepository,
                            ParquetMarketIndicatorsRepository marketIndicatorRepository,
                            com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository instruments,
                            com.cosine.stock.app.strategy.CustomSignalLibrary signalLibrary,
                            com.cosine.stock.app.strategy.StrategyConfigExe configExe,
                            com.cosine.stock.app.market.executor.ExtEvaluationContext extContext,
                            Clock clock,
                            @Value("${app.pipeline.enabled:true}") boolean pipelineEnabled,
                            @Value("${app.monitor.max-events-per-user-per-tick:"
                                    + DEFAULT_MAX_EVENTS_PER_USER_PER_TICK + "}") int maxEventsPerUserPerTick,
                            @Value("${app.monitor.max-rules-per-user:"
                                    + MonitorRuleExe.DEFAULT_MAX_RULES_PER_USER + "}") int maxRulesPerUser) {
        this.ruleRepository = ruleRepository;
        this.lotRepository = lotRepository;
        this.userRepository = userRepository;
        this.watchlistRepository = watchlistRepository;
        this.stage1Exe = stage1Exe;
        this.marketView = marketView;
        this.registry = registry;
        this.snapshotCache = snapshotCache;
        this.ladderOfficial = ladderOfficial;
        this.publisher = publisher;
        this.enrichedRepository = enrichedRepository;
        this.marketIndicatorRepository = marketIndicatorRepository;
        this.instruments = instruments;
        this.signalLibrary = signalLibrary;
        this.configExe = configExe;
        this.extContext = extContext;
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
     * 轮次/跳过计数、冷却与策略池/快照序列/异动状态登记数、竞价轮与市场产物
     * 跳过原因、最近发布量。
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
        s.put("market_skip_reason", lastMarketSkipReason);
        s.put("volume_series_entries", volumeSeries.size());
        s.put("abnormal_state_entries", abnormalStates.size());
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
        // 票08：lots 持仓批次每轮现读（无跨 tick 缓存）——增删改后下一轮评估即反映。
        // 读失败降级跳过本轮 lot 评估，但冷却沿用上一轮存活集（防冷却窗被误清——审查收口）
        List<LotRow> lotRows = List.of();
        boolean lotLoadFailed = false;
        try {
            lotRows = lotRepository.lotsForAllUsers();
        } catch (RuntimeException e) {
            lotLoadFailed = true;
            lastError = truncate("lots: " + e.getMessage());
            log.warn("monitor engine lot load failed (lots skipped this round): {}", e.getMessage());
        }
        Map<Long, List<Map<String, Object>>> byUser = groupByUser(rows);
        Set<String> lotRuleIds = lastLotRuleIds;
        if (!lotLoadFailed) {
            lotRuleIds = appendLotRules(byUser, lotRows);
            lastLotRuleIds = lotRuleIds;
        }
        if (rows.isEmpty() && lotRows.isEmpty()) {
            // lot 读失败轮仅保 lot 冷却（规则冷却照常清）；正常空态全清
            clearInactiveCooldowns(lotLoadFailed ? lotRuleIds : Set.of());
            if (!lotLoadFailed) {
                abnormalStates.clear();   // 规则全空：边缘状态一并出清（审查收口）
                volumeSeries.clear();
            }
            return List.of();
        }
        if (byUser.isEmpty()) {
            return List.of();
        }

        // 数据面一次装配全轮共享（成本防护：非逐规则重算）
        LocalDate asOf = enrichedRepository.latestPartitionDate();
        boolean needsBars = !postMarket && hasType(byUser, "price", "signal", "strategy", "abnormal", "ladder");
        boolean needsDate = hasType(byUser, "date");
        boolean needsMarket = hasType(byUser, "market");
        boolean needsSeries = !postMarket && hasType(byUser, "volume_delta", "abnormal");
        if (!needsBars && !needsDate && !needsMarket && !needsSeries) {
            return List.of();
        }
        // enriched 未就绪：price/signal/strategy 无求值面；date/market 照常评估
        // （market 走产物可用性门，见下）；volume_delta 走快照序列（冷启动跳过）
        boolean barsReady = !needsBars || asOf != null;
        Map<String, StrategyBarLike> bars = needsBars && barsReady ? dayBars(asOf) : Map.of();
        Map<String, SnapshotQuote> snapshots = snapshotIndex();

        // 盘中快照序列推进（volume_delta 差分 + abnormal 盘中价格采样；先于求值）
        if (needsSeries) {
            advanceSeries(snapshots);
        }

        // market 产物（M2-05 市场指标）：一轮至多读一次；缺失 → 跳过留痕（读取面
        // 动态 runtime_warning 由 MonitorRuleExe 承担，此处不重复）
        MonitorEvaluate.NumberLookup marketRow = null;
        if (hasType(byUser, "market")) {
            if (asOf == null) {
                lastMarketSkipReason = "enriched 未就绪, market 规则跳过";
            } else {
                try {
                    var dated = marketIndicatorRepository.readLatest(asOf);
                    if (dated.isPresent()) {
                        marketRow = marketRowLookup(dated.get().indicators());
                        lastMarketSkipReason = null;
                    } else {
                        lastMarketSkipReason = "市场指标产物未落盘, market 规则跳过";
                    }
                } catch (RuntimeException e) {
                    // 产物损坏/读失败不拖垮整轮（比照规则加载隔离，审查收口）
                    lastMarketSkipReason = "市场指标产物读取失败, market 规则跳过";
                    lastError = truncate("market indicators: " + e.getMessage());
                    log.warn("market indicator read failed (market rules skipped): {}", e.getMessage());
                }
            }
        }

        // ladder 封单数据面（一轮至多取一次：官方池 TTL 缓存共享，缺失本地回退）
        LadderPlane ladderPlane = null;
        if (!postMarket && barsReady && hasType(byUser, "ladder")) {
            ladderPlane = assembleLadderPlane(cnToday(), bars);
        }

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
        activeRuleIds.addAll(lotRuleIds);   // lot 读失败轮：保住派生规则冷却不被误清

        // 盘中轮：竞价窗口内的竞价落定专项轮（price × 竞价价 / ladder × 竞价封单）
        if (!postMarket && barsReady && hasType(byUser, "price", "ladder")) {
            runAuctionRound(byUser, budgets, today, asOf, bars, snapshots, ladderPlane);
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
                                if (rule.get("lot_id") != null) {
                                    // 票08：lot 派生价格规则（虚拟）走独立事件组装
                                    //（source='lot' + 止盈到位/止损预警 + lot 上下文 ext）
                                    evaluateLotPriceRule(budget, rule, bars, snapshots, asOf);
                                } else {
                                    evaluateThresholdRule(budget, rule, bars, snapshots,
                                            Map.<String, AuctionQuote>of(), asOf, false);
                                }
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
                        case "ladder" -> {
                            if (!postMarket && ladderPlane != null) {
                                evaluateLadderRule(budget, rule, ladderPlane, snapshots);
                            }
                        }
                        case "market" -> {
                            if (marketRow != null) {
                                evaluateMarketRule(budget, rule, marketRow, asOf);
                            }
                        }
                        case "abnormal" -> {
                            if (!postMarket && barsReady) {
                                evaluateAbnormalRule(budget, rule, bars, snapshots);
                            }
                        }
                        case "volume_delta" -> {
                            if (!postMarket) {
                                evaluateVolumeDeltaRule(budget, rule, snapshots);
                            }
                        }
                        default -> log.debug("monitor engine skip rule {} type={} (缺口域)",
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
            strategyPools.retainKeys(activePoolKeys);   // 已消失规则的基线出清
        }
        abnormalStates.keySet().removeIf(key -> {
            int cut = key.indexOf('|');
            return cut <= 0 || !activeRuleIds.contains(key.substring(0, cut));
        });   // 已删除规则的异动边缘状态出清（防无界增长）
        // volume_delta 序列的陈旧出清（prev 超 1h = 标的退出快照池）：无条件执行——
        // 原在 advanceSeries（needsSeries 守卫）内，规则删光后序列永不回收（审查收口）
        volumeSeries.values().removeIf(s -> s.prev != null
                && s.prev.tsMs() < clock.millis() - 3_600_000L);
        clearInactiveCooldowns(activeRuleIds);   // 已删除规则的冷却残留出清（防无界增长）
        return new ArrayList<>(budgets.values());
    }

    /**
     * 冷却登记出清：键次段 = 规则 id（首段 userId，ID_RE 均无竖线），本轮不在场
     * 的规则（已删除）其冷却键移除——否则同 id 删除重建继承旧冷却、且 Map 无界
     * 增长（审查收口）。
     */
    private void clearInactiveCooldowns(Set<String> activeRuleIds) {
        lastFireMs.keySet().removeIf(key -> {
            int first = key.indexOf('|');
            if (first <= 0) {
                return true;
            }
            int second = key.indexOf('|', first + 1);
            return second <= first + 1
                    || !activeRuleIds.contains(key.substring(first + 1, second));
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
        TruthExtSource truthExt = new TruthExtSource(budget.userId, asOf);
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
            // truth 信号列求值闭包（checkpoint §二十一）：csg_ → 用户信号库声明式
            // 求值；signal_ → builtin registry（per-symbol 前缀窗口为求值输入）。
            // M142：extSource 规则级单例——csg_ 定义引用 ext_ 列时经它装载当日截面
            // （列集按需增长 + 快照 memo，纯行情 truth 零 IO）
            MonitorEvaluate.TruthLookup truth =
                    field -> signalTruth(budget.userId, field, bar.window(), truthExt);
            if (!MonitorEvaluate.conditionsMet(conditions, logic, row, truth)) {
                continue;
            }
            List<String> hitSignals = hitTruthSignals(conditions, truth);
            String cooldownKey = cooldownKey(budget.userId, rule, symbol, type);
            long now = clock.millis();
            if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                continue;
            }
            // 预算受理后才登记冷却（审查收口语义，EventSink 单点化——见 acceptAndArm）
            acceptAndArm(budget, cooldownKey,
                    thresholdEvent(rule, type, symbol, bar, overlay, snapshots,
                            asOf, hitSignals, resolveSignalLabels(signalLibrary, budget.userId,
                                    truthExt.availableColumns(), hitSignals)));
        }
    }

    /**
     * 命中信号字段 → 展示标签（TSP monitor.py `_signal_label` 同语义）：
     * {@code csg_}/{@code csgi_} 用户自定义信号解析为库内名称，让告警 message
     * 显示「命中 我的信号名」而非不透明的字段 id；未知/损坏定义 fail-closed
     * 回落字段原样（与 signalTruth 同口径），builtin signal_ 交给 labelOf。
     */
    static List<String> resolveSignalLabels(
            com.cosine.stock.app.strategy.CustomSignalLibrary signalLibrary, long userId,
            List<String> hitSignals) {
        return resolveSignalLabels(signalLibrary, userId, java.util.Set.of(), hitSignals);
    }

    /** 同上（M142）：extColumns = 可评估扩展列白名单——ext 引用定义照常出标签。 */
    static List<String> resolveSignalLabels(
            com.cosine.stock.app.strategy.CustomSignalLibrary signalLibrary, long userId,
            java.util.Set<String> extColumns, List<String> hitSignals) {
        if (hitSignals == null || hitSignals.isEmpty()) {
            return hitSignals;
        }
        List<String> labels = new ArrayList<>(hitSignals.size());
        for (String field : hitSignals) {
            if (field != null && field.startsWith("csg_") && signalLibrary != null) {
                try {
                    CustomSignalLookup.CustomSignal signal =
                            signalLibrary.find(userId, field, extColumns);
                    String name = signal != null && signal.definition() != null
                            ? signal.definition().name() : null;
                    labels.add(name != null && !name.isBlank() ? name : field);
                    continue;
                } catch (RuntimeException ignored) {
                    // 定义损坏/越界：回落字段原样（fail-closed，不造名）
                }
            }
            labels.add(field);
        }
        return labels;
    }

    /** price/signal 命中事件（TSP 事件键全集镜像；conditions/logic 随事件透传）。 */
    private Map<String, Object> thresholdEvent(Map<String, Object> rule, String type,
                                               String symbol, StrategyBarLike bar,
                                               Overlay overlay,
                                               Map<String, SnapshotQuote> snapshots,
                                               LocalDate asOf, List<String> hitSignals,
                                               List<String> signalLabels) {
        Double price = overlay != null && overlay.price() != null
                ? overlay.price() : nanToNull(bar, "close");
        Double changePct = overlay != null && overlay.changePct() != null
                ? overlay.changePct() : nanToNull(bar, "change_pct");
        SnapshotQuote snapshot = snapshots.get(symbol);
        String message = text(rule.get("message"), "");
        if (message.isEmpty()) {
            message = defaultThresholdMessage(rule, price, changePct, signalLabels);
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
        event.put("signals", hitSignals == null ? new ArrayList<>() : hitSignals);
        event.put("severity", rule.get("severity"));
        event.put("conditions", conditionsOf(rule));
        event.put("logic", text(rule.get("logic"), "and"));
        event.put("evaluated_as_of", asOf == null ? null : asOf.toString());
        return event;
    }

    /**
     * 命中 truth 信号集（上游 hit_sigs 对偶）：op=truth 且 lookup 判真的条件字段。
     */
    private static List<String> hitTruthSignals(List<Map<String, Object>> conditions,
                                                MonitorEvaluate.TruthLookup truth) {
        List<String> hits = new ArrayList<>();
        if (conditions == null || truth == null) {
            return hits;
        }
        for (Map<String, Object> condition : conditions) {
            if (!"truth".equals(text(condition.get("op"), ""))) {
                continue;
            }
            String field = text(condition.get("field"), "");
            if (!field.isEmpty() && truth.isTrue(field)) {
                hits.add(field);
            }
        }
        return hits;
    }

    /**
     * truth 信号列求值（checkpoint §二十一）：csg_ → 用户信号库声明式定义经
     * {@code SignalConditionEvaluator} 逐窗口求值（entry 命中语义；未知/损坏
     * 定义 fail-closed false——保存面 runtime_warning 已声明）；signal_ →
     * builtin registry 逐窗口评估（裸 id 去前缀，entry hit 语义）；未知 id →
     * false。窗口为 enriched 日频前缀（快照覆盖价不进窗口）。
     */
    private boolean signalTruth(long userId, String field, StrategyWindow window,
                                TruthExtSource extSource) {
        if (window == null || window.isEmpty()) {
            return false;
        }
        if (field.startsWith("csg_")) {
            CustomSignalLookup.CustomSignal signal;
            try {
                signal = signalLibrary.find(userId, field, extSource.availableColumns());
            } catch (RuntimeException e) {
                return false;   // 定义损坏/越界：fail-closed（保存面已警告）
            }
            if (signal == null || !signal.entryEnabled()) {
                return false;
            }
            try {
                // M142：定义引用 ext_ 列时经规则级值源取当日截面（校验域=求值域
                // 同步扩展——白名单放行了 ext 引用，求值面必须真能取值）
                return SignalConditionEvaluator.matches(signal.definition(), window,
                        extSource.valuesFor(
                                EntryOverlay.referencedExtColumns(signal.definition()),
                                window.symbol()));
            } catch (RuntimeException e) {
                return false;   // 扩展列反查/装载失败：fail-closed（不放大单规则故障）
            }
        }
        if (field.startsWith("signal_")) {
            try {
                BuiltinStrategy strategy = registry.get(field.substring("signal_".length()));
                return strategy.evaluate(window,
                        StrategyParams.defaults(strategy.paramsSchema())).hit();
            } catch (RuntimeException e) {
                return false;   // 未知 builtin id：fail-closed
            }
        }
        return false;
    }

    private static double toDouble(Object value) {
        return value instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    /** 标的绑定扩展截面值源（M140，每窗口一个轻量 lambda；空快照值恒 NaN）。 */
    private static com.cosine.stock.domain.signal.SignalConditionEvaluator.ExtValues extValuesFor(
            com.cosine.stock.app.market.executor.ExtEvaluationContext.ExtSnapshot snapshot,
            String symbol) {
        return column -> snapshot.value(symbol, column);
    }

    /**
     * truth 闭包的规则级扩展值源（M142）：csg_ 定义引用 {@code ext_} 列时按需
     * 装载当日截面（列集合只增不减——新列首触触发快照整体重装；纯行情 truth
     * 零 IO）。单规则单实例，串行求值非线程安全。
     */
    private final class TruthExtSource {

        private final LocalDate asOf;
        private final java.util.Set<String> available;
        private final java.util.Map<String, com.cosine.stock.app.market.executor.ExtColumns.Target>
                targets = new java.util.LinkedHashMap<>();
        private com.cosine.stock.app.market.executor.ExtEvaluationContext.ExtSnapshot snapshot =
                com.cosine.stock.app.market.executor.ExtEvaluationContext.ExtSnapshot.empty();

        TruthExtSource(long userId, LocalDate asOf) {
            this.asOf = asOf;
            this.available = java.util.Set.copyOf(extContext.availableColumns());
        }

        /** 可评估扩展列白名单（{@code CustomSignalLibrary.find} 校验域同源）。 */
        java.util.Set<String> availableColumns() {
            return available;
        }

        /** 定义引用列 → 标的绑定值源（unknown 列 loud——白名单校验后理论不可达）。 */
        SignalConditionEvaluator.ExtValues valuesFor(java.util.Set<String> columns, String symbol) {
            if (columns.isEmpty()) {
                return SignalConditionEvaluator.ExtValues.MISSING;
            }
            boolean grew = false;
            for (String column : columns) {
                if (targets.containsKey(column)) {
                    continue;
                }
                var resolved = extContext.resolve(java.util.List.of(column));
                if (!resolved.unknown().isEmpty()) {
                    throw new IllegalStateException("unknown ext column: " + column);
                }
                targets.putAll(resolved.known());
                grew = true;
            }
            if (grew) {
                snapshot = extContext.load(asOf, targets);
            }
            return extValuesFor(snapshot, symbol);
        }
    }

    /** 默认消息（TSP _default_message 镜像）：条件摘要 + 现价/涨跌幅尾串。 */
    static String defaultThresholdMessage(Map<String, Object> rule, Double price, Double changePct) {
        return defaultThresholdMessage(rule, price, changePct, null);
    }

    /**
     * 命中信号前置格式（上游 monitor.py L1776-1790 同语义）：有 truth 命中时以
     * 「命中 信号1、信号2」开头（AND 规则补比较条件摘要保持信息完整），全量
     * 条件仍在 event.conditions 供前端展示——OR 规则条件多时不再全文复读。
     */
    static String defaultThresholdMessage(Map<String, Object> rule, Double price,
                                          Double changePct, List<String> hitSignals) {
        String tail = thresholdTail(price, changePct);
        if (hitSignals != null && !hitSignals.isEmpty()) {
            List<String> labels = new ArrayList<>();
            for (String signal : hitSignals) {
                labels.add(MonitorRuleFields.labelOf(signal));
            }
            String hitText = "命中 " + String.join("、", labels);
            if ("and".equalsIgnoreCase(text(rule.get("logic"), "and"))) {
                String compText = comparisonConditionsText(rule);
                if (!compText.isEmpty()) {
                    hitText += " 且 " + compText;
                }
            }
            return tail.isEmpty() ? hitText : hitText + " · " + tail;
        }
        String conditionText = conditionSummaryText(rule);
        if (!conditionText.isEmpty() && !tail.isEmpty()) {
            return conditionText + " · " + tail;
        }
        return conditionText.isEmpty() ? (tail.isEmpty() ? "监控触发" : tail) : conditionText;
    }

    /** 现价/涨跌幅尾串（「现价 12.3 · +1.5%」；双缺 → 空串）。 */
    private static String thresholdTail(Double price, Double changePct) {
        List<String> tail = new ArrayList<>();
        if (price != null) {
            tail.add("现价 " + price);
        }
        if (changePct != null) {
            tail.add(String.format(Locale.ROOT, "%+.1f%%", changePct * 100));
        }
        return String.join(" · ", tail);
    }

    /** 比较条件（op≠truth）摘要串（AND 规则命中前置的补尾）。 */
    private static String comparisonConditionsText(Map<String, Object> rule) {
        List<String> parts = new ArrayList<>();
        Object raw = rule.get("conditions");
        if (raw instanceof List<?> conditions) {
            for (Object item : conditions) {
                if (!(item instanceof Map<?, ?> condition)
                        || "truth".equals(text(condition.get("op"), ""))) {
                    continue;
                }
                String label = MonitorRuleFields.labelOf(text(condition.get("field"), ""));
                parts.add(label + text(condition.get("op"), "") + condition.get("value"));
            }
        }
        return String.join(" 且 ", parts);
    }

    /** 全量条件摘要串（无 truth 命中时的回退；旧 defaultThresholdMessage 主体）。 */
    private static String conditionSummaryText(Map<String, Object> rule) {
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
        return String.join(" " + logicWord + " ", parts);
    }

    /** 旧三参形状主体（告警解释层语义保留位）。 */
    static String legacyThresholdMessage(Map<String, Object> rule, Double price, Double changePct) {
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
        // M138：规则属主的 overlay_filter 覆盖（monitor 首个用户覆盖消费面）——
        // 每规则解析一次（非逐标的）；配置损坏 fail-closed：跳过该规则本轮、基线
        // 照常保留（上方 poolKey 已入 activePoolKeys），由签名折叠保证修复后重置。
        // M140：白名单并入可评估扩展列（截面口径与选股链同源）。
        EntryOverlay overlay;
        try {
            overlay = EntryOverlay.of(configExe.load(budget.userId, strategyId),
                    java.util.Set.copyOf(extContext.availableColumns()));
        } catch (IllegalArgumentException e) {
            log.warn("monitor rule {} overlay_filter invalid, skip this round: {}",
                    rule.get("id"), e.getMessage());
            return;
        }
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
        ScreenerStage1Exe.Stage1Result stage1 =
                pool == null
                        ? (sharedAllPool != null ? sharedAllPool.result() : stage1Exe.select(asOf, null))
                        : stage1Exe.select(asOf, pool);
        if (!stage1.ready()) {
            return;
        }
        var windows = marketView.loadWindows(stage1.candidates().stream()
                .map(ScreenerStage1Exe.Candidate::symbol).toList(), stage1.asOf());
        List<StrategyWindow> aligned = new ArrayList<>();
        Map<String, StrategyBar> barBySymbol = new LinkedHashMap<>();
        for (ScreenerStage1Exe.Candidate candidate : stage1.candidates()) {
            var candidateBars = windows.get(candidate.symbol());
            if (candidateBars == null || candidateBars.isEmpty()) {
                continue;
            }
            StrategyWindow window = ScreenerMarketView.alignedWindow(candidate.symbol(),
                    candidateBars, stage1.asOf());
            if (window != null) {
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

        // M140：overlay 扩展列截面（规则级一次装载；分区缺席 = 全 NaN fail-closed，
        // 不告警不补零——与停牌跳过同纪律。反查未知列（表被删等漂移）按配置损坏
        // 同族处理：跳过本轮，基线照常保留。）
        var extSnapshot =
                com.cosine.stock.app.market.executor.ExtEvaluationContext.ExtSnapshot.empty();
        if (!overlay.extColumns().isEmpty()) {
            var resolved = extContext.resolve(overlay.extColumns());
            if (!resolved.unknown().isEmpty()) {
                log.warn("monitor rule {} overlay ext columns unavailable ({}), skip this round",
                        rule.get("id"), String.join(", ", resolved.unknown()));
                return;
            }
            extSnapshot = extContext.load(stage1.asOf(), resolved.known());
        }

        Set<String> entryCurrent = new LinkedHashSet<>();
        Set<String> exitCurrent = new LinkedHashSet<>();
        if (strategy instanceof CrossSectionalStrategy crossSectional) {
            List<StrategySignal> signals = crossSectional.evaluateCrossSection(aligned, params);
            for (int i = 0; i < aligned.size(); i++) {
                collectSignal(aligned.get(i).symbol(),
                        overlay.andEntry(aligned.get(i), signals.get(i),
                                extValuesFor(extSnapshot, aligned.get(i).symbol())), scoreGate,
                        scoreMin, scoreMax, entryCurrent, exitCurrent);
            }
        } else {
            for (StrategyWindow window : aligned) {
                collectSignal(window.symbol(),
                        overlay.andEntry(window, strategy.evaluate(window, params),
                                extValuesFor(extSnapshot, window.symbol())), scoreGate,
                        scoreMin, scoreMax, entryCurrent, exitCurrent);
            }
        }

        String signature = strategySignature(rule, overlay);
        PoolDiffState.Diff poolDiff =
                strategyPools.update(poolKey, signature, entryCurrent, exitCurrent);
        if (!poolDiff.hasEvents()) {
            return;   // 首轮/语义编辑或无差分（TSP _rule_state_signature 镜像）
        }
        Set<String> entryFresh = poolDiff.entryFresh();
        Set<String> exitFresh = poolDiff.exitFresh();
        Set<String> poolExit = poolDiff.poolExit();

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
                                    Map<String, StrategyBar> bars,
                                    Map<String, SnapshotQuote> snapshots) {
        Object notifyEvents = rule.get("notify_events");
        if (!(notifyEvents instanceof List<?> events) || !events.contains(eventType)) {
            return;
        }
        if (!MonitorEvaluate.strategyDirectionAllows(rule.get("direction"), entrySide)) {
            return;
        }
        List<String> sorted = new ArrayList<>(symbols);
        Collections.sort(sorted);
        for (String symbol : sorted) {
            String cooldownKey = cooldownKey(budget.userId, rule, symbol, eventType);
            long now = clock.millis();
            if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                continue;
            }
            acceptAndArm(budget, cooldownKey,
                    strategyEvent(rule, strategyId, eventType, symbol, bars, snapshots));
        }
    }

    /** 策略事件（TSP 事件键镜像：strategy_id 携带、conditions/logic 置空/and）。 */
    private Map<String, Object> strategyEvent(Map<String, Object> rule, String strategyId,
                                              String eventType, String symbol,
                                              Map<String, StrategyBar> bars,
                                              Map<String, SnapshotQuote> snapshots) {
        String action = switch (eventType) {
            case EVT_BUY_SIGNAL -> "买入信号";
            case EVT_SELL_SIGNAL -> "卖出信号";
            case EVT_POOL_ENTRY -> "进入策略结果";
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
        String cooldownKey = cooldownKey(budget.userId, rule, "_date_" + todayIso, "date");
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
        long remainDays = remindDate == null ? 0 : ChronoUnit.DAYS.between(today, remindDate);
        boolean lotDerived = rule.get("lot_id") != null;   // 票08：lot 到期提醒（source='lot' + lot 上下文）
        String message = text(rule.get("message"), "");
        if (message.isEmpty()) {
            message = lotDerived
                    ? "批次到期 · " + (symbols.isEmpty() ? "" : symbols.get(0)) + lotQtyText(rule)
                    : "日期提醒 · " + todayIso;
        }
        message += remainDays <= 0 ? " · 今日到期" : " · " + remainDays + "天后到期";
        if (!lotDerived && symbols.size() > 1) {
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
        event.put("source", lotDerived ? "lot" : "date");
        event.put("type", lotDerived ? EVT_LOT_DATE : TYPE_DATE_REMINDER);
        event.put("symbol", single);
        event.put("name", singleSnapshot == null ? null : singleSnapshot.name());
        event.put("message", message);
        event.put("price", null);
        event.put("change_pct", null);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", new ArrayList<>());
        event.put("logic", "and");
        if (lotDerived) {
            event.put("lot_id", rule.get("lot_id"));
        }
        acceptAndArm(budget, cooldownKey, event);
    }

    // ─────────────────────────────────────────────── lot 持仓提醒（票08）

    /**
     * lots 表 → 派生虚拟规则注入（票08，{@link Lots#priceRule}/{@link Lots#dateRule}
     * 纯映射）：<b>不落 monitor_rules 表、每轮现读现派生、无跨 tick 缓存</b>——
     * lot 增删改后下一轮评估即时反映（工单「联动即时生效」语义，实现方式声明）。
     * 虚拟规则 id = {@code lot_{批次id}_p/_d}（cooldown 键 ruleId 位即 lot id，
     * per-lot 冷却自然成立）；批次删除后规则消失 → 下一轮不再触发，冷却残留由
     * {@link #clearInactiveCooldowns} 出清。
     */
    private Set<String> appendLotRules(Map<Long, List<Map<String, Object>>> byUser,
                                                 List<LotRow> lotRows) {
        Set<String> ids = new LinkedHashSet<>();
        for (LotRow row : lotRows) {
            Map<String, Object> lot = new LinkedHashMap<>();
            lot.put("id", String.valueOf(row.id()));
            lot.put("symbol", row.symbol());
            lot.put("qty", row.qty());
            lot.put("cost_price", row.costPrice());
            lot.put("buy_date", row.buyDate() == null ? null : row.buyDate().toString());
            lot.put("target_pct", row.targetPct());
            lot.put("stop_pct", row.stopPct());
            lot.put("remind_date", row.remindDate() == null ? null : row.remindDate().toString());
            lot.put("lead_days", row.leadDays());
            Map<String, Object> priceRule = Lots.priceRule(lot);
            if (priceRule != null) {
                byUser.computeIfAbsent(row.userId(), id -> new ArrayList<>()).add(priceRule);
                ids.add(String.valueOf(priceRule.get("id")));
            }
            Map<String, Object> dateRule = Lots.dateRule(lot);
            if (dateRule != null) {
                byUser.computeIfAbsent(row.userId(), id -> new ArrayList<>()).add(dateRule);
                ids.add(String.valueOf(dateRule.get("id")));
            }
        }
        return ids;
    }

    /**
     * lot 到价提醒求值（票08）：派生虚拟 price 规则的逐条件判定——快照价
     * （无快照回落 enriched close）≥ 目标价 → 「止盈到位」、≤ 止损价 → 「止损预警」
     *（止盈优先，一轮至多一事件）；per-lot cooldown 键 = {@code lot_{id}_p|symbol|事件}
     *（虚拟规则 cooldown_seconds=86400，重启清空同引擎口径）。事件 ext 携带
     * lot_id/target_price/stop_price（工单「告警带 lot 上下文」）。
     */
    private void evaluateLotPriceRule(EventBudget budget, Map<String, Object> rule,
                                      Map<String, StrategyBarLike> bars,
                                      Map<String, SnapshotQuote> snapshots, LocalDate asOf) {
        List<String> symbols = normalizedSymbols(symbolsOf(rule));
        if (symbols.size() != 1) {
            return;   // 派生规则恒单标的（Lots.priceRule symbols=[symbol]），防御性门
        }
        String symbol = symbols.get(0);
        StrategyBarLike bar = bars.get(symbol);
        if (bar == null) {
            return;   // enriched 无当日行：跳过（不告警不补零）
        }
        Overlay overlay = liveOverlay(snapshots.get(symbol));
        Double price = overlay != null && overlay.price() != null
                ? overlay.price() : nanToNull(bar, "close");
        if (price == null) {
            return;   // 无价格口径（不补零）
        }
        Double changePct = overlay != null && overlay.changePct() != null
                ? overlay.changePct() : nanToNull(bar, "change_pct");
        Double targetPrice = number(rule.get("target_price"));
        Double stopPrice = number(rule.get("stop_price"));
        boolean targetHit = targetPrice != null && price >= targetPrice;
        boolean stopHit = stopPrice != null && price <= stopPrice;
        if (!targetHit && !stopHit) {
            return;
        }
        String eventType = targetHit ? EVT_LOT_TARGET : EVT_LOT_STOP;
        String cooldownKey = cooldownKey(budget.userId, rule, symbol, eventType);
        long now = clock.millis();
        if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                rule.get("cooldown_seconds"))) {
            return;
        }
        SnapshotQuote snapshot = snapshots.get(symbol);
        String name = snapshot != null && snapshot.name() != null ? snapshot.name() : symbol;
        String message = (targetHit ? "止盈到位 · " : "止损预警 · ") + name + " 现价 " + price
                + (targetHit ? " ≥ 目标价 " + targetPrice : " ≤ 止损价 " + stopPrice)
                + lotQtyText(rule);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", now);
        event.put("rule_id", rule.get("id"));
        event.put("rule_name", rule.get("name"));
        event.put("strategy_id", null);
        event.put("source", "lot");
        event.put("type", eventType);
        event.put("symbol", symbol);
        event.put("name", name);
        event.put("message", message);
        event.put("price", price);
        event.put("change_pct", changePct);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", conditionsOf(rule));
        event.put("logic", text(rule.get("logic"), "or"));
        event.put("evaluated_as_of", asOf == null ? null : asOf.toString());
        // lot 上下文 ext（工单明示三键；target/stop 未设置侧如实 null）
        event.put("lot_id", rule.get("lot_id"));
        event.put("target_price", targetPrice);
        event.put("stop_price", stopPrice);
        // 预算受理后才登记冷却（同 price 路径：被截断的事件不进冷却窗）
        acceptAndArm(budget, cooldownKey, event);
    }

    /** lot 股数尾串（TSP qty_text 镜像：qty>0 才带「 · N股」）。 */
    private static String lotQtyText(Map<String, Object> rule) {
        Double qty = number(rule.get("lot_qty"));
        return qty != null && qty > 0 ? " · " + (qty == Math.rint(qty)
                ? String.valueOf(qty.longValue()) : String.valueOf(qty)) + "股" : "";
    }

    // ─────────────────────────────────────────────── 竞价专项轮

    /**
     * 竞价落定专项轮：窗口内对 scope=symbols/all 的 price 规则用竞价价评估
     * （共用求值路径，仅覆盖源不同）、<b>ladder 规则用竞价封单口径评估</b>
     * （票06：触板标的 auction_unmatched=未匹配量（手）为封单量、×100×竞价价为
     * 封单额——竞价触板时未匹配买量即封单；触板判定 = 竞价价触及理论涨停价
     * ±0.005 元（{@code ScreenerLadderAssembler.TOUCH_TOLERANCE} 同口径），且
     * 前日连板（梯队视野）成立）。未就绪 → 跳过整轮留痕。预算与主轮共享
     * （每 tick 上限语义）；cooldown 与主轮同键（ruleId|symbol|ladder）防连续轮重复。
     */
    private void runAuctionRound(Map<Long, List<Map<String, Object>>> byUser,
                                 Map<Long, EventBudget> budgets, LocalDate today,
                                 LocalDate asOf, Map<String, StrategyBarLike> bars,
                                 Map<String, SnapshotQuote> snapshots,
                                 LadderPlane ladderPlane) {
        if (!ladderOfficial.auctionWindowActive(today)) {
            return;
        }
        Set<String> codes = new LinkedHashSet<>();
        for (Map.Entry<Long, List<Map<String, Object>>> userEntry : byUser.entrySet()) {
            long uid = userEntry.getKey();
            for (Map<String, Object> rule : userEntry.getValue()) {
                String type = String.valueOf(rule.get("type"));
                boolean lotDerived = rule.get("lot_id") != null;   // 票08：lot 到价提醒只在主轮（快照/enriched close 口径，不进竞价轮）
                boolean priceOrLadder = ("price".equals(type) && !lotDerived) || "ladder".equals(type);
                if (!priceOrLadder || ("ladder".equals(type) && ladderPlane == null)) {
                    continue;
                }
                // 三种 scope 的取数集都进（watchlist_group 展开成员——此前只收
                // symbols/all 使分组规则在竞价轮静默跳过，审查 nit 收口）
                switch (String.valueOf(rule.get("scope"))) {
                    case "symbols" -> codes.addAll(normalizedSymbols(symbolsOf(rule)));
                    case "all" -> codes.addAll(("ladder".equals(type)
                            ? ladderPlane.candidates() : bars.keySet()).stream()
                            .limit(AUCTION_MAX_CODES).toList());
                    case "watchlist_group" -> codes.addAll(
                            groupMembers(uid, parseGroupId(rule.get("group_id"))));
                    default -> { }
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
        // M148 翻面：声明限价面一轮装配一次（instruments mtime 自愈缓存）
        Map<String, com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository.InstrumentRow>
                instrumentCatalog = instruments.all();
        for (Map.Entry<Long, List<Map<String, Object>>> entry : byUser.entrySet()) {
            EventBudget budget = budgets.get(entry.getKey());
            if (budget == null) {
                continue;
            }
            for (Map<String, Object> rule : entry.getValue()) {
                String type = String.valueOf(rule.get("type"));
                if ((!"price".equals(type) && !"ladder".equals(type)) || rule.get("lot_id") != null) {
                    continue;   // 票08：lot 派生规则不进竞价轮（主轮专属，声明语义）
                }
                try {
                    if ("price".equals(type)) {
                        evaluateThresholdRule(budget, rule, bars, snapshots, auction, asOf, true);
                    } else if (ladderPlane != null) {
                        evaluateAuctionLadderRule(budget, rule, auction, bars, today, snapshots,
                                instrumentCatalog);
                    }
                } catch (RuntimeException e) {
                    log.warn("auction round rule evaluation failed (round continues): id={} err={}",
                            rule.get("id"), e.getMessage());
                }
            }
        }
    }

    // ─────────────────────────────────────────────── ladder（票06）

    /**
     * 官方口径封单数据面（一轮装配一次，runRound 传参共享）：official 模式 =
     * 票02 涨停池（seal_money &gt; 0 的池成员具备封单口径，boards=continue_day_cnt）；
     * 回退模式 = 官方池缺失（无密钥/3002/网络）→ 本地连板为候选（如实进求值面，
     * 无封单口径恒不触发——不冒充官方、不静默为空）。
     */
    private record LadderPlane(boolean officialMode,
                               Map<String, SealEntry> sealed,
                               List<String> candidates) {
    }

    /** 单标的封单口径（LadderDevExe.SealData 同构 + boards 梯队深度）。 */
    private record SealEntry(double sealMoney, Double lastPrice, Double changePct,
                             String name, Integer boards) {
    }

    /** ladder 封单面装配（官方池 date 参数 = 上海今日——盘中口径，非 enriched 分区日）。 */
    private LadderPlane assembleLadderPlane(LocalDate today, Map<String, StrategyBarLike> bars) {
        var pools = ladderOfficial.pools(today);
        if (pools.isPresent()) {
            Map<String, SealEntry> sealed = new TreeMap<>();
            for (LimitUpPoolEntry entry : pools.get().limitUps()) {
                if (entry.sealMoney() != null && entry.sealMoney() > 0) {
                    sealed.put(entry.thscode(), new SealEntry(entry.sealMoney(),
                            entry.lastPrice(), entry.changePct(), entry.name(),
                            entry.continueDayCnt()));
                }
            }
            List<String> candidates = new ArrayList<>(sealed.keySet());
            return new LadderPlane(true, sealed, candidates);
        }
        // 本地回退：候选 = 本地连板（consecutive_limit_ups > 0），供竞价轮触板判定
        // 与主轮「无封单口径不触发」的如实语义
        List<String> candidates = new ArrayList<>();
        for (Map.Entry<String, StrategyBarLike> entry : bars.entrySet()) {
            if (entry.getValue().bar().consecutiveLimitUps() > 0) {
                candidates.add(entry.getKey());
            }
        }
        return new LadderPlane(false, Map.of(), candidates);
    }

    /**
     * ladder 主轮求值（TSP _evaluate_ladder × LadderDevExe 官方口径镜像）：
     * direction=down（翘板）无跌停封单源恒不触发；命中 = 封单值 &gt; 0 且
     * ≤ threshold（封单走弱）；sealed_vol 比较值 = seal_money/(last_price×100)
     * （官方量价算术，last_price 缺失 = 数据缺失跳过）。
     */
    private void evaluateLadderRule(EventBudget budget, Map<String, Object> rule,
                                    LadderPlane plane, Map<String, SnapshotQuote> snapshots) {
        if (!"up".equals(text(rule.get("direction"), "up"))) {
            return;   // down：跌停池端点不在票02 四族，无封单源（票03 warning 面、LadderDevExe 同门禁）
        }
        String metric = text(rule.get("metric"), "sealed_vol");
        Double threshold = number(rule.get("threshold"));
        if (threshold == null) {
            return;
        }
        for (String symbol : resolveLadderCandidates(rule, budget.userId, plane)) {
            SealEntry seal = plane.sealed().get(symbol);
            if (seal == null) {
                continue;   // 无封单口径（官方缺失/非池成员/本地回退）：fail-closed 不触发
            }
            Double value = sealedValueOf(seal, metric);
            if (!MonitorEvaluate.ladderSealHit(value, threshold)) {
                continue;
            }
            String cooldownKey = cooldownKey(budget.userId, rule, symbol, EVT_LADDER);
            long now = clock.millis();
            if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                continue;
            }
            acceptAndArm(budget, cooldownKey, ladderEvent(rule, LadderDevExe.TYPE_UP, symbol, metric, threshold, value, seal.lastPrice(), seal.changePct(), seal.name(), seal.boards(), snapshots, "official"));
        }
    }

    /**
     * ladder 竞价落定轮求值（票06）：竞价触板标的以 auction_unmatched 为封单口径
     * （主轮官方池在竞价窗口尚未成形——竞价口径是窗口内唯一封单源）。候选须
     * 前日连板（梯队视野，ScreenerLadderAssembler 竞价 pending 行同门禁）且竞价价
     * 触及理论涨停价 ±0.005 元；未匹配量缺失/为 0 = 无封单口径跳过。
     */
    private void evaluateAuctionLadderRule(EventBudget budget, Map<String, Object> rule,
                                           Map<String, AuctionQuote> auction,
                                           Map<String, StrategyBarLike> bars, LocalDate today,
                                           Map<String, SnapshotQuote> snapshots,
                                           Map<String, com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository.InstrumentRow> instrumentCatalog) {
        if (!"up".equals(text(rule.get("direction"), "up"))) {
            return;
        }
        String metric = text(rule.get("metric"), "sealed_vol");
        Double threshold = number(rule.get("threshold"));
        if (threshold == null) {
            return;
        }
        // scope=all = 竞价行情全集逐标的过触板门（此前传 null 解析器返回空集——
        // 竞价口径恰是窗口内唯一封单源，死路修复，审查收口）
        for (String symbol : resolveLadderAuctionCandidates(rule, budget.userId, auction)) {
            AuctionQuote quote = auction.get(symbol);
            if (quote == null) {
                continue;   // 竞价轮无该标的竞价行情：跳过（数据未就绪不造数）
            }
            StrategyBarLike bar = bars.get(symbol);
            long prevStreak = bar == null ? 0 : bar.bar().consecutiveLimitUps();
            if (prevStreak <= 0 || quote.auctionPrice() == null || quote.auctionPrice() <= 0) {
                continue;   // 不在前日梯队视野 / 竞价价缺失：竞价封单口径不成立
            }
            // M148 翻面：声明限价（as_of==当日）优先、会话参考价现算兜底，皆缺 →
            // 不判定（不落合成回退——历史复权因子无法证明当日除权参考价）
            Double limitUpBoxed = ScreenerLadderAssembler.effectiveLimitUp(symbol, today,
                    quote.name(), quote.preClosePrice(), instrumentCatalog.get(symbol));
            if (limitUpBoxed == null) {
                continue;   // 生效涨停价不可得：不臆造参考价
            }
            double limitUp = limitUpBoxed;
            if (quote.auctionPrice() < limitUp
                    - ScreenerLadderAssembler.TOUCH_TOLERANCE) {
                continue;   // 未触板：未匹配量无「封单」语义
            }
            Double unmatched = quote.auctionUnmatched();
            if (unmatched == null || unmatched <= 0) {
                continue;   // 无未匹配量 = 无竞价封单
            }
            // metric 换算：auction_unmatched 为手（sealed_vol 直用）；sealed_amount = 手×100股×竞价价
            double value = "sealed_amount".equals(metric)
                    ? unmatched * 100 * quote.auctionPrice() : unmatched;
            if (!MonitorEvaluate.ladderSealHit(value, threshold)) {
                continue;
            }
            String cooldownKey = cooldownKey(budget.userId, rule, symbol, EVT_LADDER);
            long now = clock.millis();
            if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                continue;
            }
            acceptAndArm(budget, cooldownKey, ladderEvent(rule, LadderDevExe.TYPE_UP, symbol, metric, threshold, value, quote.auctionPrice(), quote.auctionPct() == null ? null : quote.auctionPct(), quote.name(), (int) Math.min(prevStreak + 1, Integer.MAX_VALUE), snapshots, "auction"));
        }
    }

    /** metric → 封单比较值：sealed_amount=官方 seal_money（元）；sealed_vol=手数推导。 */
    private static Double sealedValueOf(SealEntry seal, String metric) {
        if ("sealed_amount".equals(metric)) {
            return seal.sealMoney();
        }
        if (seal.lastPrice() == null || seal.lastPrice() <= 0) {
            return null;   // last_price 缺失 → 手数口径数据缺失（不补零）
        }
        return seal.sealMoney() / (seal.lastPrice() * 100);
    }

    /** ladder 事件（TSP _evaluate_ladder / LadderDevExe hitEvent 同构 + boards/sealed_mode ext）。 */
    private Map<String, Object> ladderEvent(Map<String, Object> rule, String warnLabel,
                                            String symbol, String metric, double threshold,
                                            double sealedValue, Double price, Double changePct,
                                            String name, Integer boards,
                                            Map<String, SnapshotQuote> snapshots,
                                            String sealedMode) {
        String message = text(rule.get("message"), "");
        if (message.isEmpty()) {
            message = LadderDevExe.sealedMessage(warnLabel, sealedValue, threshold,
                    "sealed_amount".equals(metric));
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", clock.millis());
        event.put("rule_id", rule.get("id"));
        event.put("rule_name", rule.get("name"));
        event.put("strategy_id", null);
        event.put("source", "ladder");
        event.put("type", warnLabel);
        event.put("symbol", symbol);
        SnapshotQuote snapshot = snapshots.get(symbol);
        event.put("name", firstNonBlank(name,
                snapshot == null ? null : snapshot.name(), symbol));
        event.put("message", message);
        event.put("price", price);
        event.put("change_pct", changePct);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", new ArrayList<>());
        event.put("logic", "and");
        event.put("sealed_value", sealedValue);
        event.put("sealed_metric", metric);
        event.put("boards", boards);
        event.put("sealed_mode", sealedMode);
        return event;
    }

    // ─────────────────────────────────────────────── volume_delta（票06）

    /**
     * volume_delta 求值（TSP _evaluate_volume_delta 镜像，单轮差值 → 窗口差值）：
     * scope 解析 → basic_filter 粗过滤 → 窗口差值 ≥ 阈值 → &gt;5 只合并批量事件 /
     * 逐标的单事件（cooldown 键 TSP 同构）。序列冷启动（窗口内无差分）→ 跳过。
     */
    private void evaluateVolumeDeltaRule(EventBudget budget, Map<String, Object> rule,
                                         Map<String, SnapshotQuote> snapshots) {
        String metric = text(rule.get("metric"), "volume");
        boolean amountMetric = "amount".equals(metric);
        Double threshold = number(rule.get(amountMetric ? "threshold_amount" : "threshold_volume"));
        if (threshold == null) {
            return;
        }
        int windowMinutes = windowMinutesOf(rule);
        Map<String, Object> basicFilter = rule.get("basic_filter") instanceof Map<?, ?> raw
                ? toStringKeyMap(raw) : Map.of();
        if (basicFilter.containsKey("market_cap_min") || basicFilter.containsKey("float_cap_min")
                || basicFilter.containsKey("float_cap_max")) {
            log.debug("volume_delta rule {} share-based filter items skipped "
                    + "(no share source in snapshot)", rule.get("id"));
        }
        long nowMs = clock.millis();
        record VdHit(String symbol, SnapshotQuote snapshot, double value) {
        }
        List<VdHit> hits = new ArrayList<>();
        for (String symbol : resolveVdCandidates(rule, budget.userId, snapshots)) {
            SnapshotQuote snapshot = snapshots.get(symbol);
            if (snapshot == null) {
                continue;   // 无快照：无求值面（不告警不补零）
            }
            if (!VolumeDeltaWindows.passesBasicFilter(snapshot.lastPrice(), snapshot.amount(),
                    snapshot.name(), basicFilter)) {
                continue;
            }
            SymbolSeries series = volumeSeries.get(symbol);
            VolumeDeltaWindows.TickDelta windowDelta = series == null
                    ? VolumeDeltaWindows.TickDelta.NONE
                    : VolumeDeltaWindows.windowDelta(series.deltas, nowMs, windowMinutes);
            if (!windowDelta.present()) {
                continue;   // 冷启动/窗口内无差分：跳过（工单声明语义）
            }
            Double value = amountMetric ? windowDelta.amount() : windowDelta.volume();
            if (value == null) {
                continue;   // amount 序列不完整（任一差值缺额）→ 口径不成立，不补零
            }
            if (value >= threshold) {
                hits.add(new VdHit(symbol, snapshot, value));
            }
        }
        if (hits.isEmpty()) {
            return;
        }
        hits.sort((a, b) -> Double.compare(b.value(), a.value()));   // TSP 降序镜像
        if (hits.size() > VD_BATCH_THRESHOLD) {
            String names = joinNames(hits.stream().map(VdHit::snapshot).toList(), 8);
            String message = text(rule.get("message"), "");
            if (message.isEmpty()) {
                message = "放量 · " + windowMinutes + "分钟增量 >= " + thresholdText(threshold,
                        amountMetric) + " · 共 " + hits.size() + " 只: " + names;
            }
            String cooldownKey = cooldownKey(budget.userId, rule, VD_BATCH_KEY, EVT_VOLUME_DELTA);
            long now = clock.millis();
            if (!MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                acceptAndArm(budget, cooldownKey, volumeDeltaEvent(rule, "", "", null,
                        message, null, windowMinutes, null));
            }
            return;
        }
        for (VdHit hit : hits) {
            String cooldownKey = cooldownKey(budget.userId, rule, hit.symbol(), EVT_VOLUME_DELTA);
            long now = clock.millis();
            if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                continue;
            }
            String message = text(rule.get("message"), "");
            if (message.isEmpty()) {
                message = "放量 · " + windowMinutes + "分钟增量 " + thresholdText(hit.value(),
                        amountMetric) + " >= " + thresholdText(threshold, amountMetric);
            }
            Double price = hit.snapshot().lastPrice();
            Double changePct = hit.snapshot().changePct() == null
                    ? null : hit.snapshot().changePct() / 100.0;
            acceptAndArm(budget, cooldownKey, volumeDeltaEvent(rule, hit.symbol(), hit.snapshot().name() == null ? hit.symbol() : hit.snapshot().name(), price, message, changePct, windowMinutes, hit.value()));
        }
    }

    /** volume_delta 事件（TSP _event 同构：type=轮询放量 + volume_delta/window ext）。 */
    private Map<String, Object> volumeDeltaEvent(Map<String, Object> rule, String symbol,
                                                 String name, Double price, String message,
                                                 Double changePct, int windowMinutes,
                                                 Double delta) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", clock.millis());
        event.put("rule_id", rule.get("id"));
        event.put("rule_name", rule.get("name"));
        event.put("strategy_id", null);
        event.put("source", "volume_delta");
        event.put("type", "轮询放量");
        event.put("symbol", symbol);
        event.put("name", name);
        event.put("message", message);
        event.put("price", price);
        event.put("change_pct", changePct);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", new ArrayList<>());
        event.put("logic", "and");
        event.put("volume_delta", delta);
        event.put("volume_delta_window", windowMinutes);
        return event;
    }

    /** 量/额阈值文案（TSP 口径镜像）：amount 万元 / volume 手。 */
    private static String thresholdText(double value, boolean amountMetric) {
        return amountMetric ? String.format(Locale.ROOT, "%,.0f 万元", value / 1e4)
                : String.format(Locale.ROOT, "%,.0f 手", value);
    }

    /** 批量事件名称串（TSP 镜像：前 8 名 + 「等」；缺失回填 symbol）。 */
    private static String joinNames(List<SnapshotQuote> snapshots, int limit) {
        List<String> names = new ArrayList<>(Math.min(limit, snapshots.size()));
        for (int i = 0; i < snapshots.size() && i < limit; i++) {
            SnapshotQuote s = snapshots.get(i);
            names.add(s.name() == null ? s.symbol() : s.name());
        }
        return String.join("、", names) + (snapshots.size() > limit ? "等" : "");
    }

    /** window_minutes 解析（1/3/5/10/15 白名单；非法回退 normalize 缺省 5）。 */
    private static int windowMinutesOf(Map<String, Object> rule) {
        Object raw = rule.get("window_minutes");
        if (raw instanceof Number n) {
            int v = n.intValue();
            if (VolumeDeltaWindows.WINDOW_MINUTES.contains(v)) {
                return v;
            }
        }
        return 5;
    }

    // ─────────────────────────────────────────────── market（票06）

    /**
     * market 求值：M2-05 市场指标产物装配的「市场行」上求值条件树（一规则至多
     * 一事件，symbol 为空串——市场行无标的身份）；产物缺列（null 子分等）条件
     * false（NaN≡null 语义）。cooldown 键 symbol 段 = {@link #MARKET_ROW_KEY}。
     */
    private void evaluateMarketRule(EventBudget budget, Map<String, Object> rule,
                                    MonitorEvaluate.NumberLookup marketRow, LocalDate asOf) {
        List<Map<String, Object>> conditions = conditionsOf(rule);
        String logic = text(rule.get("logic"), "and");
        if (!MonitorEvaluate.conditionsMet(conditions, logic, marketRow)) {
            return;
        }
        String cooldownKey = cooldownKey(budget.userId, rule, MARKET_ROW_KEY, EVT_MARKET);
        long now = clock.millis();
        if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                rule.get("cooldown_seconds"))) {
            return;
        }
        String message = text(rule.get("message"), "");
        if (message.isEmpty()) {
            message = defaultThresholdMessage(rule, null, null);
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", now);
        event.put("rule_id", rule.get("id"));
        event.put("rule_name", rule.get("name"));
        event.put("strategy_id", null);
        event.put("source", "market");
        event.put("type", "market");
        event.put("symbol", "");
        event.put("name", null);
        event.put("message", message);
        event.put("price", null);
        event.put("change_pct", null);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", conditions);
        event.put("logic", logic);
        event.put("evaluated_as_of", asOf == null ? null : asOf.toString());
        acceptAndArm(budget, cooldownKey, event);
    }

    /**
     * 市场行取数（M2-05 MarketIndicators 四件 → market_* 白名单列；未映射字段
     * NaN——个股列在市场行上恒缺失，条件 false fail-closed）。比率/子分 null =
     * 数据缺失 NaN（不补零）。
     */
    private static MonitorEvaluate.NumberLookup marketRowLookup(
            MarketIndicators indicators) {
        Map<String, Double> values = new LinkedHashMap<>();
        putIfNotNull(values, "market_temperature",
                indicators.temperature() == null ? null : indicators.temperature().score());
        if (indicators.breadth() != null) {
            putIfNotNull(values, "market_breadth_above_ma5_ratio",
                    indicators.breadth().aboveMa5Ratio());
            putIfNotNull(values, "market_breadth_above_ma20_ratio",
                    indicators.breadth().aboveMa20Ratio());
            putIfNotNull(values, "market_breadth_above_ma60_ratio",
                    indicators.breadth().aboveMa60Ratio());
            values.put("market_advance_ratio",
                    indicators.breadth().changeKnownCount() > 0
                            ? (double) indicators.breadth().advancingCount()
                            / indicators.breadth().changeKnownCount()
                            : Double.NaN);
        }
        if (indicators.concentration() != null) {
            putIfNotNull(values, "market_concentration_top10_gain",
                    indicators.concentration().top10PctGainShare());
            putIfNotNull(values, "market_concentration_top10_amount",
                    indicators.concentration().top10AmountShare());
        }
        putIfNotNull(values, "market_active_index", indicators.activeMarketIndex());
        return field -> values.getOrDefault(field, Double.NaN);
    }

    // ─────────────────────────────────────────────── abnormal（票06）

    /**
     * abnormal 求值（TSP _evaluate_abnormal_rule 逐条镜像）：窗口/方向过滤后取
     * 接近度最高窗口 → closeness ≥ threshold_pct/100 → <b>边缘触发</b>
     * （False→True 跳变才告警，首轮观测不触发；跌出视野置 False——回升可再触发）。
     * 事件 ext 携带 abnormal_window/value/threshold/closeness + 六类标签
     * （{@link AbnormalMoves#detectLabels}，日频涨跌停 + 盘中快照序列形态）。
     */
    private void evaluateAbnormalRule(EventBudget budget, Map<String, Object> rule,
                                      Map<String, StrategyBarLike> bars,
                                      Map<String, SnapshotQuote> snapshots) {
        double threshold = abnormalThresholdOf(rule);
        String direction = text(rule.get("direction"), "both");
        String windowFilter = text(rule.get("abnormal_window"), "any");
        Set<String> scopeSymbols = switch (text(rule.get("scope"), "all")) {
            case "symbols" -> new LinkedHashSet<>(normalizedSymbols(symbolsOf(rule)));
            case "watchlist_group" -> new LinkedHashSet<>(
                    groupMembers(budget.userId, parseGroupId(rule.get("group_id"))));
            default -> null;   // all（normalize 缺省）/sector（保存面已声明缺口）
        };
        String ruleId = String.valueOf(rule.get("id"));
        Set<String> seen = new LinkedHashSet<>();
        List<String> universe = scopeSymbols == null
                ? bars.keySet().stream().sorted().toList()
                : scopeSymbols.stream().sorted().toList();
        for (String symbol : universe) {
            StrategyBarLike bar = bars.get(symbol);
            if (bar == null) {
                continue;   // enriched 无行：无日频窗口面，跳过（不补零）
            }
            seen.add(ruleId + "|" + symbol);
            AbnormalMoves.WindowStat best = null;
            for (AbnormalMoves.WindowStat stat : AbnormalMoves
                    .dailyWindows(bar.closesAsc(), symbol).values()) {
                if (!"any".equals(windowFilter) && !windowFilter.equals(stat.window())) {
                    continue;
                }
                if (!MonitorEvaluate.abnormalDirectionAllows(direction, stat.value())) {
                    continue;
                }
                if (best == null || stat.closeness() > best.closeness()) {
                    best = stat;
                }
            }
            boolean condition = best != null && best.closeness() >= threshold;
            String stateKey = ruleId + "|" + symbol;
            Boolean previous = abnormalStates.put(stateKey, condition);
            if (previous == null || previous || !condition) {
                continue;   // 首轮观测不触发 / 持续超阈不重复 / 未达阈
            }
            String eventType = best.value() > 0 ? EVT_ABNORMAL_UP : EVT_ABNORMAL_DOWN;
            String cooldownKey = cooldownKey(budget.userId, rule, symbol, eventType);
            long now = clock.millis();
            if (MonitorEvaluate.cooling(lastFireMs.get(cooldownKey), now,
                    rule.get("cooldown_seconds"))) {
                continue;
            }
            acceptAndArm(budget, cooldownKey, abnormalEvent(rule, eventType, symbol, bar, best, snapshots));
        }
        // 本轮未出现的标的（跌出视野）状态置 False 而非删除（TSP 镜像：删除会被
        // 当成「首轮观测」而漏报，置 False 才能在回升穿过阈值时再次告警）
        for (String key : abnormalStates.keySet()) {
            if (key.startsWith(ruleId + "|") && !seen.contains(key)) {
                abnormalStates.put(key, Boolean.FALSE);
            }
        }
    }

    /** abnormal 事件（TSP _abnormal_message/_evaluate_abnormal_rule 事件键镜像 + labels ext）。 */
    private Map<String, Object> abnormalEvent(Map<String, Object> rule, String eventType,
                                              String symbol, StrategyBarLike bar,
                                              AbnormalMoves.WindowStat best,
                                              Map<String, SnapshotQuote> snapshots) {
        SnapshotQuote snapshot = snapshots.get(symbol);
        String name = snapshot != null && snapshot.name() != null ? snapshot.name() : symbol;
        boolean st = AbnormalMoves.isStName(name);
        Double price = snapshot != null && snapshot.lastPrice() != null
                ? snapshot.lastPrice() : bar.close();
        Double changePct = snapshot != null && snapshot.changePct() != null
                ? snapshot.changePct() / 100.0 : bar.changePct();
        String board = AbnormalMoves.boardOf(symbol);
        String state = best.closeness() >= 1 ? "已达异常波动阈值" : "接近异常波动阈值";
        String message = text(rule.get("message"), "");
        if (message.isEmpty()) {
            message = String.format(Locale.ROOT, "%s %s偏离值 %+.2f%%/阈值%.0f%% (%s%s) 接近度%.0f%%, %s",
                    name, best.window(), best.value() * 100, best.threshold() * 100,
                    board, st ? "·ST" : "", best.closeness() * 100, state);
        }
        // 六类标签（日频涨跌停锁板 + 盘中快照序列形态；序列冷启动 → 仅日频标签）
        SymbolSeries series = volumeSeries.get(symbol);
        AbnormalMoves.IntradayShape shape = AbnormalMoves.intradayShape(
                series == null ? List.of() : series.prices,
                AbnormalMoves.DEFAULT_INTRADAY_WINDOW_MS,
                AbnormalMoves.DEFAULT_RAPID_SPAN_MS, ABNORMAL_SHARP_PCT, ABNORMAL_RAPID_PCT);
        boolean limitUp = bar.bar().consecutiveLimitUps() > 0;
        boolean limitDown = bar.bar().consecutiveLimitDowns() > 0;
        List<String> labels = AbnormalMoves.detectLabels(limitUp, limitDown, shape);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", clock.millis());
        event.put("rule_id", rule.get("id"));
        event.put("rule_name", rule.get("name"));
        event.put("strategy_id", null);
        event.put("source", "abnormal");
        event.put("type", eventType);
        event.put("symbol", symbol);
        event.put("name", name);
        event.put("message", message);
        event.put("price", price);
        event.put("change_pct", changePct);
        event.put("signals", new ArrayList<>());
        event.put("severity", rule.get("severity"));
        event.put("conditions", new ArrayList<>());
        event.put("logic", "and");
        event.put("abnormal_window", best.window());
        event.put("abnormal_value", round4(best.value()));
        event.put("abnormal_threshold", best.threshold());
        event.put("abnormal_closeness", round4(best.closeness()));
        event.put("abnormal_labels", labels);
        return event;
    }

    /** threshold_pct/100（TSP 镜像：越界 [0,1.5] 回退 0.7）。 */
    private static double abnormalThresholdOf(Map<String, Object> rule) {
        Double raw = number(rule.get("threshold_pct"));
        if (raw == null) {
            return 0.7;
        }
        double threshold = raw / 100;
        return threshold > 0 && threshold <= 1.5 ? threshold : 0.7;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    // ─────────────────────────────────────────────── 盘中快照序列（票06）

    /** 每标的序列状态（差分 prev + 窗口差值 + 价格采样；见 {@link #volumeSeries}）。 */
    private static final class SymbolSeries {

        VolumeDeltaWindows.Sample prev = null;
        List<VolumeDeltaWindows.TimedDelta> deltas = List.of();
        List<AbnormalMoves.PriceSample> prices = List.of();
    }

    /**
     * 序列推进（主轮、求值前；TSP _update_volume_delta 编排镜像）：守卫位由
     * 引擎编排（sameDay / 连续竞价 / 开盘保护——prev 早于当节起点而 cur 已入节）；
     * prev 恒更新（重置分支 prev 也更新，TSP 同语义）；差值/价格采样按保留窗修剪；
     * 跌出快照池 1 小时的标的整条出清（防无界增长）。
     */
    private void advanceSeries(Map<String, SnapshotQuote> snapshots) {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(MarketSessions.CN_TZ);
        boolean continuous = MarketSessions.isContinuousSession(now);
        long sessionStartMs = continuous ? sessionStartMs(now) : -1;
        long nowMs = clock.millis();
        LocalDate today = now.toLocalDate();
        for (SnapshotQuote quote : snapshots.values()) {
            Double volume = quote.volume();
            Double price = quote.lastPrice();
            boolean hasVolume = volume != null && Double.isFinite(volume);
            boolean hasPrice = price != null && Double.isFinite(price) && price > 0;
            if (!hasVolume && !hasPrice) {
                continue;
            }
            SymbolSeries series = volumeSeries.computeIfAbsent(quote.symbol(),
                    k -> new SymbolSeries());
            VolumeDeltaWindows.Sample cur = new VolumeDeltaWindows.Sample(nowMs,
                    hasVolume ? volume : Double.NaN,
                    quote.amount());
            boolean sameDay = series.prev != null
                    && ZonedDateTime.ofInstant(Instant.ofEpochMilli(series.prev.tsMs()),
                    MarketSessions.CN_TZ).toLocalDate().equals(today);
            boolean crossedSessionStart = sessionStartMs > 0 && series.prev != null
                    && series.prev.tsMs() < sessionStartMs && cur.tsMs() >= sessionStartMs;
            VolumeDeltaWindows.TickDelta delta = VolumeDeltaWindows.onTick(
                    series.prev, cur, sameDay, continuous, crossedSessionStart);
            series.prev = cur;   // prev 恒更新（TSP 镜像）
            if (delta.present()) {
                List<VolumeDeltaWindows.TimedDelta> next =
                        new ArrayList<>(series.deltas.size() + 1);
                next.addAll(series.deltas);
                next.add(new VolumeDeltaWindows.TimedDelta(nowMs, delta.volume(),
                        delta.amount()));
                series.deltas = VolumeDeltaWindows.retain(next, nowMs);
            } else {
                series.deltas = VolumeDeltaWindows.retain(series.deltas, nowMs);
            }
            if (hasPrice) {
                List<AbnormalMoves.PriceSample> next =
                        new ArrayList<>(series.prices.size() + 1);
                next.addAll(series.prices);
                next.add(new AbnormalMoves.PriceSample(nowMs, price));
                // 保留窗 = 30 分钟盘中窗口 + 裕量（速度判定只需相邻采样）
                series.prices = pruneOlder(next, nowMs,
                        AbnormalMoves.DEFAULT_INTRADAY_WINDOW_MS + 60_000L);
            }
        }
        volumeSeries.values().removeIf(s -> s.prev != null && s.prev.tsMs() < nowMs - 3_600_000L);
    }
    // （陈旧序列出清已提升为 runRound 无条件步骤——上方主流程尾部）

    /** 当节连续竞价起点毫秒（上午 09:30 / 下午 13:00，北京时间）。 */
    private static long sessionStartMs(ZonedDateTime cnNow) {
        LocalTime start = cnNow.toLocalTime().isBefore(LocalTime.NOON)
                ? LocalTime.of(9, 30) : LocalTime.of(13, 0);
        return cnNow.toLocalDate().atTime(start).atZone(MarketSessions.CN_TZ)
                .toInstant().toEpochMilli();
    }

    /** 时间戳修剪（ts &gt; now − window 保留；纯函数式，入参不变）。 */
    private static List<AbnormalMoves.PriceSample> pruneOlder(List<AbnormalMoves.PriceSample> samples,
                                                              long nowMs, long windowMs) {
        long cutoff = nowMs - windowMs;
        List<AbnormalMoves.PriceSample> out = new ArrayList<>(samples.size());
        for (AbnormalMoves.PriceSample s : samples) {
            if (s.tsMs() > cutoff) {
                out.add(s);
            }
        }
        return out;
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

    /**
     * ladder 面 scope 解析：symbols 精确、watchlist_group 分组成员、all = 封单面
     * 候选集（official = 池成员全集；本地回退 = 本地连板——如实进求值面以声明
     * 「无封单口径」，而非静默为空）；sector 等无求值面 → 空集（票03 声明）。
     * plane 为 null（主轮官方面缺失）时 all 面不展开（本地回退无封单口径，
     * fail-closed 不触发——竞价轮走 {@link #resolveLadderAuctionCandidates}）。
     */
    private List<String> resolveLadderCandidates(Map<String, Object> rule, long userId,
                                                 LadderPlane plane) {
        return switch (text(rule.get("scope"), "symbols")) {
            case "symbols" -> normalizedSymbols(symbolsOf(rule));
            case "all" -> plane == null ? List.of() : plane.candidates();
            case "watchlist_group" -> groupMembers(userId, parseGroupId(rule.get("group_id")));
            default -> List.of();
        };
    }

    /**
     * ladder 竞价轮 scope 解析：all = 竞价行情全集（触板门逐标的判定，非空集——
     * 竞价口径是窗口内唯一封单源，审查死路修复）；symbols/watchlist_group 精确展开。
     */
    private List<String> resolveLadderAuctionCandidates(Map<String, Object> rule, long userId,
                                                        Map<String, AuctionQuote> auction) {
        return switch (text(rule.get("scope"), "symbols")) {
            case "symbols" -> normalizedSymbols(symbolsOf(rule));
            case "all" -> auction.keySet().stream().sorted().toList();
            case "watchlist_group" -> groupMembers(userId, parseGroupId(rule.get("group_id")));
            default -> List.of();
        };
    }

    /** volume_delta 面 scope 解析（normalize 缺省 all；sector 组合保存面已拒）。 */
    private List<String> resolveVdCandidates(Map<String, Object> rule, long userId,
                                             Map<String, SnapshotQuote> snapshots) {
        return switch (text(rule.get("scope"), "all")) {
            case "symbols" -> normalizedSymbols(symbolsOf(rule));
            case "watchlist_group" -> groupMembers(userId, parseGroupId(rule.get("group_id")));
            case "all" -> snapshots.keySet().stream().sorted().toList();
            default -> List.of();
        };
    }

    /** 首个非空白字符串（名称解析：官方池名 → 快照名 → symbol 兜底）。 */
    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return null;
    }

    private static void putIfNotNull(Map<String, Double> values, String key, Double value) {
        values.put(key, value == null || !Double.isFinite(value) ? Double.NaN : value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toStringKeyMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    // ─────────────────────────────────────────────── 行快照装配

    /**
     * enriched 最新日 bar（asOf 当日有行的标的；LadderDevExe.dayBars 同一构造路径）。
     * 每轮至多装配一次、轮内全规则共享（runRound 传参）——<b>不跨 tick 缓存</b>：
     * 当日分区在盘后管道/补种下可变，跨 tick 缓存会吞掉新数据（审查修复回退）。
     * 同时携带末段收盘序列（≤31 根，abnormal 日频窗口族 3d/10d/30d 输入）。
     */
    private Map<String, StrategyBarLike> dayBars(LocalDate asOf) {
        Map<String, List<StrategyBar>> windows =
                marketView.loadAllWindows(asOf);
        Map<String, StrategyBarLike> bars = new TreeMap<>();
        for (Map.Entry<String, List<StrategyBar>> entry
                : windows.entrySet()) {
            StrategyWindow window = ScreenerMarketView.alignedWindow(entry.getKey(),
                    entry.getValue(), asOf);
            if (window != null) {
                bars.put(entry.getKey(), new StrategyBarLike(window.latest(), tailCloses(window),
                        window));
            }
        }
        return bars;
    }

    /** 窗口末段收盘序列（升序、≤ {@value #ABNORMAL_MAX_CLOSES} 根——30d 窗口需求 +1）。 */
    private static double[] tailCloses(StrategyWindow window) {
        int size = window.size();
        int take = Math.min(size, ABNORMAL_MAX_CLOSES);
        double[] out = new double[take];
        for (int i = 0; i < take; i++) {
            out[take - 1 - i] = window.bar(i).close();   // bar(i)=i 根之前：升序填充
        }
        return out;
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

    /** 行快照（enriched bar 的白名单列取数；NaN≡null 语义在 NumberLookup 契约内）。
     * window = 当日止前缀窗口（truth 信号列求值输入，checkpoint §二十一；
     * 快照覆盖价不进窗口——信号条件为日频字段，覆盖价只进阈值行 lookup）。 */
    record StrategyBarLike(StrategyBar bar, double[] closesAsc, StrategyWindow window) {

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
                               ScreenerStage1Exe.Stage1Result result) {
    }

    /**
     * 策略池基线 + 进/出池差分（M139 Site 1 PoolDiffState 接缝）：
     * 「首轮/语义编辑只记基线不触发」与三向差分（entryFresh/exitFresh/poolExit）
     * 的唯一实现点——此前散在 evaluateStrategyRule 尾部四行 + 静态 diff，
     * 语义编辑重置语义不可直测（M138 overlay 签名向量就落在这里）。
     */
    static final class PoolDiffState {

        private record PoolState(Set<String> entry, Set<String> exit, String signature) {
        }

        private final ConcurrentHashMap<String, PoolState> pools = new ConcurrentHashMap<>();

        /** 差分产物（三集合至多一空；基线轮全空）。 */
        record Diff(Set<String> entryFresh, Set<String> exitFresh, Set<String> poolExit,
                    boolean firstRoundOrEdited) {
            static final Diff EMPTY = new Diff(Set.of(), Set.of(), Set.of(), true);

            /** 有任一非空差分（基线轮恒 false——不触发是语义的一部分）。 */
            boolean hasEvents() {
                return !firstRoundOrEdited
                        && !(entryFresh.isEmpty() && exitFresh.isEmpty() && poolExit.isEmpty());
            }
        }

        /**
         * 提交本期集合并返回与上期的差分。签名变化（含首轮 null 基线）→ 只记
         * 基线、返回 EMPTY（firstRoundOrEdited=true——与 TSP _rule_state_signature
         * 镜像语义一致：编辑后的第一轮不触发，防陈旧批量误报）。
         */
        Diff update(String poolKey, String signature, Set<String> entryCurrent,
                    Set<String> exitCurrent) {
            PoolState previous = pools.put(poolKey,
                    new PoolState(Set.copyOf(entryCurrent), Set.copyOf(exitCurrent), signature));
            if (previous == null || !previous.signature().equals(signature)) {
                return Diff.EMPTY;
            }
            return new Diff(
                    minus(entryCurrent, previous.entry()),
                    minus(exitCurrent, previous.exit()),
                    minus(previous.entry(), entryCurrent),
                    false);
        }

        /** 规则消失时出清基线（runRound retainAll 语义的落点）。 */
        void retainKeys(java.util.Set<String> activePoolKeys) {
            pools.keySet().retainAll(activePoolKeys);
        }

        int size() {
            return pools.size();
        }

        private static Set<String> minus(Set<String> current, Set<String> previous) {
            Set<String> out = new LinkedHashSet<>(current);
            out.removeAll(previous);
            return out;
        }
    }

    /**
     * 语义签名（TSP _rule_state_signature 镜像）：类型/策略/评分界/scope/标的/
     * 方向/通知事件任一变化 → 基线重置（防「score_min 70→90 后批量误报移出」）；
     * message 等展示字段不在签名内（编辑不重置，TSP 向量同语义）。
     * M138：折叠 overlay <b>内容向量</b>（每轮重新解析的实例身份不可用——必须是
     * 跨轮稳定的确定性序列化；编辑叠加条件 → 基线重置，防覆盖门变化后的陈旧
     * 进/出池 diff——与 score_min 编辑同语义）。
     */
    private static String strategySignature(Map<String, Object> rule, EntryOverlay overlay) {
        return rule.get("type") + "|" + rule.get("strategy_id") + "|" + rule.get("score_min")
                + "|" + rule.get("score_max") + "|" + rule.get("scope") + "|" + rule.get("symbols")
                + "|" + rule.get("direction") + "|" + rule.get("notify_events")
                + "|overlay=" + overlay.signatureVector();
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

    /**
     * 冷却键 = {@code userId|ruleId|symbol|eventType}（userId 段为票08 审查收口：
     * 用户 B 的存储规则 id 恰为 {@code lot_{A批次id}_p} 形状时，全局键会把 A 的
     * lot 派生告警压入冷却——按用户分域后互不影响）。
     */
    private static String cooldownKey(long userId, Map<String, Object> rule, String symbol,
                                      Object eventType) {
        return userId + "|" + rule.get("id") + "|" + symbol + "|" + eventType;
    }

    /**
     * 受理并登记冷却（M139 Site 1 EventSink 接缝）——「budget-accept 必须在冷却
     * 登记<b>之前</b>」（审查收口：被预算截断的事件不得进入冷却窗，否则条件持续
     * 满足时整个 cooldown 窗内零补发）这一顺序不变量的唯一实现点。此前该二行
     * 在 10 处手写内联，各有 1 次回归机会；收进一处后不可重犯。
     * 冷却判定（MonitorEvaluate.cooling）留在各评估点——彼处需要以 return/continue
     * 中断不同形状的求值流程，强行上收反而把控制流藏进布尔返回。
     *
     * @return true = 已受理（已登记冷却）
     */
    private boolean acceptAndArm(EventBudget budget, String cooldownKey, Map<String, Object> event) {
        if (!budget.accept(event)) {
            return false;
        }
        lastFireMs.put(cooldownKey, clock.millis());
        return true;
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
                MarketSessions.CN_TZ).toLocalDate();
    }
}
