package com.cosine.stock.app.ai;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.expert.ExpertOpinion;
import com.cosine.stock.app.pipeline.PipelineCompletionListener;
import com.cosine.stock.app.pipeline.PostMarketPipeline;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.client.exception.ReportErrors;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.TradingDayProbe;
import com.cosine.stock.domain.market.TradingDayVerdict;
import com.cosine.stock.domain.report.Provenance;
import com.cosine.stock.domain.report.Report;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.storage.mining.MiningScheduleRepository;
import com.cosine.stock.infrastructure.storage.report.ReportRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 三时段 AI 日报调度（票 M5-04；spec Q3：独立调度器，不塞 PipelineScheduler）。
 * 风格与 M1 {@code PipelineScheduler} 一致：自管单线程 ScheduledExecutorService +
 * fixedDelay 轮询窗口（不依赖全局 @EnableScheduling），时钟注入（可测）。
 *
 * <p><b>三时段触发口径</b>：
 * <ul>
 *   <li>盘前（{@link #PERIOD_MORNING_CODE}）：北京时间 ≥ 09:00 窗口轮询触发；</li>
 *   <li>午盘：北京时间 ≥ 11:35 窗口轮询触发；</li>
 *   <li>盘后：<b>不设时刻</b>——实现 {@link PipelineCompletionListener} 挂 M1 盘后管道
 *       完成信号（enriched-update 为其步骤，SUCCEEDED 落账后回调；skipped 幂等跳过
 *       不回调），即「enriched 完成信号后置钩子」，非硬编码 15:30。</li>
 * </ul>
 *
 * <p><b>跳过/降级语义</b>（spec Q3）：非交易日（M1 交易日历探针，探针缺席回退周几
 * 近似）跳过轮询档；盘前/午盘数据包缺失不跳过——输入包面以「（缺失）」降级组装
 * （{@link ReportInputPackSource}），报告照常生成、provenance.dataCoverage 如实下降。
 *
 * <p><b>幂等</b>：UNIQUE(period, trade_date)——触发前先查 {@link ReportRepository}
 * 命中即复用；并发/重复落库撞 UNIQUE（DataIntegrityViolationException）同样归复用。
 * 编排失败（含 AI-101 未配置）fail-closed 留痕下轮重试，不产半份假报告。
 *
 * <p><b>provenance 聚合</b>（§10.7 五元组）：dataCoverage = 四专家 coverage 均值；
 * confidence = 专家最低档；generatedAt = now(clock)；model = AI_MODEL_NAME；
 * riskNotice = 固定文案（不构成投资建议）。
 *
 * <p><b>周度自动挖掘消费</b>（spec Q3 并入本票）：同轮 tick 内消费
 * mining_schedule（enabled 且 weekday 匹配且当日未触发过——V25 last_triggered_date
 * 留痕）→ {@link MiningRunExe} 提交（source="scheduled"、force=false、默认全 builtin
 * 因子 + ma_golden_cross + 调度表预算档）。调度无用户上下文——借首个 ACTIVE ADMIN
 * （PipelineJobRunner 同款先例）；MINING-DUP（同参 run 在跑）视同已触发留痕。
 */
@Component
public class ReportScheduler implements PipelineCompletionListener {

    private static final Logger log = LoggerFactory.getLogger(ReportScheduler.class);

    /** 盘前窗口起点（北京时间；plan §10.2「盘前 09:00 数据就绪」）。 */
    static final LocalTime PREMARKET_AT = LocalTime.of(9, 0);
    /** 午盘窗口起点（北京时间 11:35）。 */
    static final LocalTime MIDDAY_AT = LocalTime.of(11, 35);
    /** tick 节拍（秒）——窗口语义不需要精确 cron，先例 PipelineScheduler 同风格。 */
    static final long TICK_SEC = 60;
    /** 编排 block 上限：fan-out 预算 8min + decision 150s 的量级余量。 */
    static final Duration GENERATION_TIMEOUT = Duration.ofMinutes(11);

    /** 报告级固定风险提示（§10.7 riskNotice 文案）。 */
    public static final String RISK_NOTICE =
            "本报告由 AI 自动生成，仅供研究参考，不构成任何投资建议；数据可能缺失、"
                    + "延迟或有偏差，模型输出可能存在错误，请以交易所与官方披露为准并独立判断。";

    /** 挖掘策略面固定消费参数（票 04 指定：全 builtin 因子 + ma_golden_cross）。 */
    static final String MINING_STRATEGY = "ma_golden_cross";
    /** 因子清单上限（MiningRunExe MAX_FACTORS 同值）。 */
    private static final int MAX_FACTORS = 48;

    /** 单次生成结果（调度观测面）。 */
    enum Outcome { GENERATED, REUSED, FAILED }

    /** 挖掘提交缝（可测性：生产 = {@link ScheduledMiningSubmitter} 适配 MiningRunExe）。 */
    @FunctionalInterface
    public interface MiningSubmitter {
        String submit(long userId, Map<String, Object> request, String source, boolean force);
    }

    private final Clock clock;
    private final Optional<TradingDayProbe> tradingDayProbe;
    private final ReportRepository reports;
    private final AnalysisOrchestrateExe orchestrator;
    private final ReportRenderExe renderer;
    private final ReportInputPackSource inputs;
    private final MiningScheduleRepository miningSchedule;
    private final UserRepository users;
    private final FactorRegistry factors;
    private final StrategyRegistry strategies;
    private final MiningSubmitter miningSubmitter;
    private final boolean enabled;
    private final String modelName;

    /**
     * 订阅推送挂载（票 M5-05；字段注入保持票04 构造签名不变——单测可直设或留 null
     * 关闭推送面）。{@link ReportNotifyExe#notify} 契约不抛出，推送失败不影响生成。
     */
    @Autowired(required = false)
    volatile ReportNotifyExe reportNotifier;

    /**
     * 决策信号抽取/评估挂载（候选票 03；同 reportNotifier 可选字段注入惯例）。
     * 抽取失败只记日志不影响报告本体；盘后评估在 close 报告后尽力而为。
     */
    @Autowired(required = false)
    volatile com.cosine.stock.app.decision.DecisionSignalExe decisionSignals;

    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean ticking = new AtomicBoolean();
    private volatile ScheduledExecutorService scheduler;

    @Autowired
    public ReportScheduler(Clock clock, Optional<TradingDayProbe> tradingDayProbe,
                           ReportRepository reports, AnalysisOrchestrateExe orchestrator,
                           ReportRenderExe renderer, ReportInputPackSource inputs,
                           MiningScheduleRepository miningSchedule, UserRepository users,
                           FactorRegistry factors, StrategyRegistry strategies,
                           MiningSubmitter miningSubmitter,
                           @Value("${app.ai.report.enabled:true}") boolean enabled,
                           @Value("${AI_MODEL_NAME:unknown}") String modelName) {
        this.clock = clock;
        this.tradingDayProbe = tradingDayProbe;
        this.reports = reports;
        this.orchestrator = orchestrator;
        this.renderer = renderer;
        this.inputs = inputs;
        this.miningSchedule = miningSchedule;
        this.users = users;
        this.factors = factors;
        this.strategies = strategies;
        this.miningSubmitter = miningSubmitter;
        this.enabled = enabled;
        this.modelName = modelName == null || modelName.isBlank() ? "unknown" : modelName.trim();
    }

    // ---------------------------------------------------------------- 生命周期

    @PostConstruct
    public void start() {
        if (!enabled) {
            log.info("ai report scheduler disabled (app.ai.report.enabled=false)");
            return;
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ai-report-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::tickSafe, TICK_SEC, TICK_SEC, TimeUnit.SECONDS);
        log.info("ai report scheduler started: premarket={} midday={} close=post-market pipeline hook",
                PREMARKET_AT, MIDDAY_AT);
    }

    @PreDestroy
    public void stop() {
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
        }
        started.set(false);
    }

    /** 单轮异常只记日志，调度不中断（PipelineScheduler 同语义）。 */
    void tickSafe() {
        if (!ticking.compareAndSet(false, true)) {
            return;
        }
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("ai report schedule tick failed (will retry next interval): {}", e.getMessage());
        } finally {
            ticking.set(false);
        }
    }

    // ---------------------------------------------------------------- 三时段触发

    /** 单轮窗口检查：交易日 + 窗口到达 + 当日该时段无报告 → 生成；随后消费周度挖掘。 */
    public void runOnce() {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(MarketSessions.CN_TZ);
        LocalDate today = now.toLocalDate();
        if (!isKnownNotTradingDay(now)) {
            if (windowReached(now, PREMARKET_AT)) {
                generateIfAbsent(Report.PERIOD_MORNING, today);
            }
            if (windowReached(now, MIDDAY_AT)) {
                generateIfAbsent(Report.PERIOD_MIDDAY, today);
            }
        }
        tryWeeklyMining(today);
    }

    /** 盘后档挂载点（票 M5-04）：M1 盘后管道 SUCCEEDED 回调（enriched 完成信号）。 */
    @Override
    public void onPipelineSucceeded(String jobName, LocalDate tradeDate) {
        if (!PostMarketPipeline.NAME.equals(jobName) || tradeDate == null) {
            return;
        }
        try {
            Outcome outcome = generateIfAbsent(Report.PERIOD_CLOSE, tradeDate);
            log.info("close report on pipeline completion: {} for {}", outcome, tradeDate);
        } catch (RuntimeException e) {
            log.warn("close report generation failed (job result unaffected): {}", e.getMessage());
        }
        // 候选票03：盘后 enriched 就绪 → 前向归因评估（尽力而为，不阻断管道语义）
        com.cosine.stock.app.decision.DecisionSignalExe signals = decisionSignals;
        if (signals != null) {
            try {
                int evaluated = signals.evaluatePending();
                if (evaluated > 0) {
                    log.info("decision signals evaluated: {} progressed", evaluated);
                }
            } catch (RuntimeException e) {
                log.warn("decision signal evaluation failed: {}", e.getMessage());
            }
        }
    }

    /** 决策信号卡抽取（报告落库后；失败只记日志不回滚报告）。 */
    private void extractDecisionSignal(Report report, AnalysisReport wire,
                                       ReportInputPackSource.Focus focus) {
        com.cosine.stock.app.decision.DecisionSignalExe signals = decisionSignals;
        if (signals == null || focus.code() == null || focus.code().isBlank()) {
            return;
        }
        try {
            boolean stored = signals.extractFromReport(report.id(), focus.code(),
                    report.tradeDate(), report.period(), wire);
            if (stored) {
                log.info("decision signal extracted: report={} symbol={}",
                        report.id(), focus.code());
            }
        } catch (RuntimeException e) {
            log.warn("decision signal extraction failed (report unaffected): {}", e.getMessage());
        }
    }

    /** 纯函数：窗口到达判定（now ≥ 起点；同日语义由调用方轮询节拍承载）。 */
    static boolean windowReached(ZonedDateTime now, LocalTime windowAt) {
        return !now.toLocalTime().isBefore(windowAt);
    }

    /**
     * 幂等生成入口：已有报告复用 → 不编排；否则编排→渲染→落库。
     * UNIQUE 冲突（并发/重复）归复用；编排失败 FAILED 留痕（不抛出、不产假报告）。
     */
    Outcome generateIfAbsent(String periodCode, LocalDate tradeDate) {
        if (reports.findByPeriodAndTradeDate(periodCode, tradeDate).isPresent()) {
            log.debug("report {}/{} exists, reuse (idempotent)", periodCode, tradeDate);
            return Outcome.REUSED;
        }
        try {
            generateAndStore(periodCode, tradeDate);
            return Outcome.GENERATED;
        } catch (DataIntegrityViolationException e) {
            // 并发/重复触发撞 UNIQUE(period, trade_date)：已有报告胜出，复用
            log.info("report {}/{} inserted concurrently, reuse existing (UNIQUE guard)", periodCode, tradeDate);
            return Outcome.REUSED;
        } catch (RuntimeException e) {
            log.warn("report {} on {} generation failed (will retry next window tick): {}",
                    periodCode, tradeDate, e.getMessage());
            return Outcome.FAILED;
        }
    }

    /** 编排→渲染→落库链（票 04 ③；编排/渲染/仓储只调用不修改——票 01/02/03 产物）。 */
    private void generateAndStore(String periodCode, LocalDate tradeDate) {
        ReportInputPackSource.Focus focus = inputs.focus();
        String periodLabel = Report.PERIOD_LABELS.get(periodCode);
        Map<String, String> segments = inputs.segments(periodLabel, tradeDate, focus);
        AnalysisOrchestrateExe.AnalysisRun run = new AnalysisOrchestrateExe.AnalysisRun(
                focus.code(), focus.name(), tradeDate.toString(), periodLabel, segments);
        AnalysisReport wire = orchestrator.execute(run)
                .block(GENERATION_TIMEOUT);
        if (wire == null) {
            throw new BizException(AnalysisOrchestrateExe.AI_ORCHESTRATE_FAILED, "编排空返回");
        }
        // 方法学指纹（VT RunManifest 移植，吸收矩阵 2026-09-13）：四专家+decision
        // sysPrompt 资产 + 模型标识 → sha256；资产变更即指纹变化，报告页/审计可 diff
        String methodologyHash = RunManifest.methodologyHash(modelName, java.util.Map.of(
                "technical", com.cosine.stock.app.ai.expert.ExpertPromptAssets.TECHNICAL_SYSPROMPT,
                "intel", com.cosine.stock.app.ai.expert.ExpertPromptAssets.INTEL_SYSPROMPT,
                "risk", com.cosine.stock.app.ai.expert.ExpertPromptAssets.RISK_SYSPROMPT,
                "specialist", com.cosine.stock.app.ai.expert.ExpertPromptAssets.SPECIALIST_SYSPROMPT,
                "decision", com.cosine.stock.app.ai.expert.ExpertPromptAssets.DECISION_SYSPROMPT));
        Provenance provenance = new Provenance(
                meanCoverage(wire.experts()),
                lowestConfidence(wire.experts()),
                Instant.now(clock),
                modelName,
                RISK_NOTICE,
                methodologyHash);
        assertCompleteProvenance(provenance);   // 票05：五元组缺一 fail-closed，不落库
        String html = renderer.render(wire, provenance);
        String title = "AI 日报 · " + periodLabel + " · " + tradeDate
                + (focus.code() == null ? "" : " · " + focus.code());
        Report report = new Report(UUID.randomUUID().toString().replace("-", ""),
                periodCode, tradeDate, title, html, provenance, null, null);
        reports.insert(report);
        extractDecisionSignal(report, wire, focus);   // 候选票03：信号卡抽取（尽力而为）
        notifyStored(report, wire);   // 票05：落库成功后尽力而为推送（复用分支不经过此处）
        log.info("ai report stored: period={} tradeDate={} stock={} coverage={} confidence={}",
                periodCode, tradeDate, focus.code(), provenance.dataCoverage(), provenance.confidence());
    }

    /**
     * 披露五元组横切校验（票 M5-05，§10.7/§10.8）：任一缺失 fail-closed 不落库——
     * {@code BizException(REPORT-001)} 消息如实列出 {@link Provenance#missingFields()}。
     * missing 词表为域内固定常量（数据覆盖率/置信度/生成时间/模型标识/风险提示），
     * 非外部输入回显，故不经 {@code safe()}（safe 白名单会剥除中文使消息失义）；
     * 除此之外本消息零动态内容，安全红线（无密钥/无堆栈）成立。调度链捕获为
     * FAILED 留痕下轮重试，绝不落半披露报告。
     */
    static void assertCompleteProvenance(Provenance provenance) {
        List<String> missing = provenance == null ? List.of("披露五元组") : provenance.missingFields();
        if (!missing.isEmpty()) {
            throw new BizException(ReportErrors.PARAM_INVALID,
                    "披露五元组不完整，fail-closed 不落库: 缺失 " + String.join("、", missing));
        }
    }

    /** 票05 推送挂载：落库成功后的尽力而为面（notifier 未装配 = 单测关闭推送）。 */
    private void notifyStored(Report report, AnalysisReport wire) {
        ReportNotifyExe notifier = reportNotifier;
        if (notifier == null) {
            return;
        }
        notifier.notify(report, wire);
    }

    // ---------------------------------------------------------------- 周度挖掘消费

    /** 周度自动挖掘：enabled + weekday 匹配 + 当日未触发过 → submit(source="scheduled")。 */
    void tryWeeklyMining(LocalDate today) {
        Map<String, Object> config = miningSchedule.load();
        if (!Boolean.TRUE.equals(config.get("mining_schedule_enabled"))) {
            return;
        }
        int weekday = ((Number) config.get("mining_schedule_weekday")).intValue();
        if (!weekdayMatches(today.getDayOfWeek(), weekday)) {
            return;
        }
        if (miningSchedule.lastTriggeredDate().filter(today::equals).isPresent()) {
            log.debug("weekly mining already triggered on {}, skip (idempotent)", today);
            return;
        }
        long userId = firstActiveAdminId();
        if (userId < 0) {
            log.warn("weekly mining skipped: no ACTIVE admin user available to own the run");
            return;
        }
        String profile = String.valueOf(config.get("mining_schedule_budget_profile"));
        Map<String, Object> request = defaultMiningRequest(profile);
        try {
            String runId = miningSubmitter.submit(userId, request, "scheduled", false);
            miningSchedule.markTriggered(today);
            log.info("weekly mining triggered: userId={} runId={} weekday={} profile={}",
                    userId, runId, weekday, profile);
        } catch (BizException e) {
            if (MiningErrors.SIGNATURE_ACTIVE.equals(e.getErrCode())) {
                // 同参 run 已在跑：周度触发目标已达成，视同已触发留痕（当日不再重试）
                miningSchedule.markTriggered(today);
                log.info("weekly mining deduped (same-signature run active), marked triggered: {}", today);
                return;
            }
            throw e;   // 其余（配额等）交 tickSafe 隔离留痕，未留痕 → 下轮窗口内重试
        }
    }

    /** 默认挖掘请求：全 builtin 因子（stock 域，≤48）+ ma_golden_cross + 调度表预算档。 */
    Map<String, Object> defaultMiningRequest(String budgetProfile) {
        List<String> factorIds = factors.builtins().stream()
                .filter(spec -> spec.assetTypes() == null || spec.assetTypes().contains("stock"))
                .map(spec -> spec.id())
                .distinct()
                .limit(MAX_FACTORS)
                .toList();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("asset_type", "stock");
        request.put("budget_profile", budgetProfile);
        request.put("factor_names", factorIds);
        if (strategies.find(MINING_STRATEGY).isPresent()) {
            request.put("strategy_ids", List.of(MINING_STRATEGY));
        }
        return request;
    }

    /** V23 weekday 域 0..4 = 周一..周五（TSP ge=0 le=4 同域）→ Java DayOfWeek 对齐。 */
    static boolean weekdayMatches(DayOfWeek day, int scheduleWeekday) {
        return day.getValue() - 1 == scheduleWeekday;
    }

    /** 调度面借用首个 ACTIVE ADMIN id（PipelineJobRunner 先例；无 → -1）。 */
    private long firstActiveAdminId() {
        return users.findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE").stream()
                .filter(u -> u.getId() != null)
                .findFirst()
                .map(UserEntity::getId)
                .orElse(-1L);
    }

    // ---------------------------------------------------------------- 聚合小件（纯函数可测）

    /** provenance.dataCoverage：四专家覆盖率均值（null 专家按 0 计；空表 null=不可得）。 */
    static Double meanCoverage(List<ExpertOpinion> experts) {
        if (experts == null || experts.isEmpty()) {
            return null;
        }
        return experts.stream()
                .mapToDouble(op -> op == null ? 0.0 : op.coverage())
                .average()
                .orElse(0.0);
    }

    /** provenance.confidence：专家最低档（LOW < MEDIUM < HIGH；空表 null=不可得）。 */
    static String lowestConfidence(List<ExpertOpinion> experts) {
        if (experts == null || experts.isEmpty()) {
            return null;
        }
        ExpertOpinion.Confidence lowest = null;
        for (ExpertOpinion op : experts) {
            if (op == null) {
                continue;
            }
            ExpertOpinion.Confidence c = op.confidenceValue();
            if (lowest == null || c.ordinal() < lowest.ordinal()) {
                lowest = c;
            }
        }
        return lowest == null ? null : lowest.name();
    }

    // ---------------------------------------------------------------- 交易日历（M1 探针先例照抄）

    private boolean isKnownNotTradingDay(ZonedDateTime now) {
        TradingDayProbe probe = tradingDayProbe.orElse(null);
        if (probe == null) {
            return now.getDayOfWeek().getValue() >= 6;
        }
        try {
            return probe.isTradingDay() == TradingDayVerdict.NOT_TRADING;
        } catch (RuntimeException e) {
            return now.getDayOfWeek().getValue() >= 6;
        }
    }
}
