package com.cosine.stock.app.ai;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.AnalysisOrchestrateExe.AnalysisRun;
import com.cosine.stock.app.ai.expert.ExpertInputPack;
import com.cosine.stock.app.ai.expert.ExpertOpinion;
import com.cosine.stock.client.exception.ReportErrors;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.domain.market.TradingDayProbe;
import com.cosine.stock.domain.report.Provenance;
import com.cosine.stock.domain.report.Report;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.storage.mining.MiningScheduleRepository;
import com.cosine.stock.infrastructure.storage.report.ReportRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 票 M5-04 调度单测（Clock 注入、零真实 LLM——编排面经 {@code ExpertCall}/
 * {@code DecisionCall} stub，票 02 同款缝）：① 交易日历跳过；② 盘前数据包缺失
 * 降级生成（coverage 如实）；③ 幂等复用 + 盘后管道完成钩子；④ 周度挖掘窗口
 * 触发一次；⑤ UNIQUE 冲突归复用不抛出。
 */
class ReportSchedulerTest {

    private static final ZoneId CN = MarketSessions.CN_TZ;
    /** 2026-09-09 = 周三（weekday 索引 2，V23 域 0=周一）。 */
    private static final LocalDate WEDNESDAY = LocalDate.of(2026, 9, 9);
    private static final Instant MORNING_0905 = WEDNESDAY.atStartOfDay(CN).toInstant()
            .plus(Duration.ofMinutes(9 * 60 + 5));

    // ---------------------------------------------------------------- fixtures

    /** 可拨动时钟（Asia/Shanghai；窗口/触发判定全部随它走）。 */
    static final class MutableClock extends Clock {
        private Instant instant;
        private final ZoneId zone = CN;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zoneId) {
            return Clock.fixed(instant, zoneId);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    /** reports 表 stub（只需幂等查询 + insert；JdbcTemplate 置 null 不触碰）。 */
    static final class StubReports extends ReportRepository {
        final Map<String, Report> byKey = new LinkedHashMap<>();
        int insertCalls;
        boolean insertConflictsUnique;

        StubReports() {
            super(null);
        }

        @Override
        public Optional<Report> findByPeriodAndTradeDate(String period, LocalDate tradeDate) {
            return Optional.ofNullable(byKey.get(period + "|" + tradeDate));
        }

        @Override
        public void insert(Report report) {
            if (insertConflictsUnique) {
                throw new DataIntegrityViolationException("uq_reports_period_trade_date");
            }
            insertCalls++;
            byKey.put(report.period() + "|" + report.tradeDate(), report);
        }
    }

    /** mining_schedule stub（三键 + 触发留痕）。 */
    static final class StubSchedule extends MiningScheduleRepository {
        boolean enabled;
        int weekday = 4;
        String profile = "balanced";
        LocalDate triggered;
        int marks;

        StubSchedule() {
            super(null);
        }

        @Override
        public Map<String, Object> load() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("mining_schedule_enabled", enabled);
            out.put("mining_schedule_weekday", weekday);
            out.put("mining_schedule_budget_profile", profile);
            return out;
        }

        @Override
        public Optional<LocalDate> lastTriggeredDate() {
            return Optional.ofNullable(triggered);
        }

        @Override
        public void markTriggered(LocalDate date) {
            triggered = date;
            marks++;
        }
    }

    /** users stub（只供「首个 ACTIVE ADMIN」借用面）。 */
    static final class StubUsers implements UserRepository {
        final List<UserEntity> admins;

        StubUsers(List<UserEntity> admins) {
            this.admins = admins;
        }

        @Override
        public List<UserEntity> findByRoleAndStatusOrderByIdAsc(String role, String status) {
            return admins;
        }

        @Override
        public Optional<Long> lockSystemUserForRegistration() {
            return Optional.of(0L);
        }

        @Override
        public Optional<UserEntity> findByUsername(String username) {
            return Optional.empty();
        }

        @Override
        public long countByIdGreaterThan(Long id) {
            // 假仓储无 SYSTEM 哨兵行：全量计数即可（等价原 countBy 语义）
            return admins.size();
        }

        @Override
        public <S extends UserEntity> S save(S entity) {
            return entity;
        }

        @Override
        public <S extends UserEntity> Iterable<S> saveAll(Iterable<S> entities) {
            return entities;
        }

        @Override
        public Optional<UserEntity> findById(Long id) {
            return Optional.empty();
        }

        @Override
        public boolean existsById(Long id) {
            return false;
        }

        @Override
        public Iterable<UserEntity> findAll() {
            return admins;
        }

        @Override
        public Iterable<UserEntity> findAllById(Iterable<Long> ids) {
            return List.of();
        }

        @Override
        public long count() {
            return admins.size();
        }

        @Override
        public void deleteById(Long id) {
        }

        @Override
        public void delete(UserEntity entity) {
        }

        @Override
        public void deleteAllById(Iterable<? extends Long> ids) {
        }

        @Override
        public void deleteAll(Iterable<? extends UserEntity> entities) {
        }

        @Override
        public void deleteAll() {
        }
    }

    /** id=1 的 ACTIVE ADMIN（UserEntity id 无公开 setter——测试覆写 getter）。 */
    private static UserEntity adminWithId(long id) {
        return new UserEntity("admin", "hash", "管理员", "ADMIN") {
            @Override
            public Long getId() {
                return id;
            }
        };
    }

    /** 编排 stub：四专家意见固定（coverage 0.5；置信度含 low）+ decision 计数。 */
    private static AnalysisOrchestrateExe stubOrchestrator(AtomicInteger decisions,
                                                           AtomicReference<String> technicalSeg) {
        return new AnalysisOrchestrateExe(
                Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL, seg -> {
                            technicalSeg.set(seg);
                            return Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_TECHNICAL, "high"));
                        },
                        AnalysisOrchestrateExe.EXPERT_INTEL,
                        seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_INTEL, "medium")),
                        AnalysisOrchestrateExe.EXPERT_RISK,
                        seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_RISK, "low")),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST,
                        seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_SPECIALIST, "high"))),
                seg -> {
                    decisions.incrementAndGet();
                    return Mono.just(new AnalysisReport("model-echo", "model-echo", "综合总结",
                            new AnalysisReport.SignalDistribution("technical", "intel", "risk"),
                            new AnalysisReport.Dashboard("情报面", "核心结论", "作战计划", "数据视角"),
                            null));
                },
                Duration.ofSeconds(5));
    }

    private static ExpertOpinion opinion(String id, String confidence) {
        ExpertOpinion op = new ExpertOpinion();
        op.expertId = id;
        op.title = id + " 标题";
        op.viewpoint = "观点正文";
        op.confidence = confidence;
        op.dataCoverage = 0.5;
        op.risks = List.of(id + " 风险");
        op.degraded = false;
        return op;
    }

    /** 输入包 stub：四段全部缺失态组装（「（缺失）」占位）——降级语义断言载体。 */
    private static ReportInputPackSource degradedInputs() {
        return new ReportInputPackSource() {
            @Override
            public Focus focus() {
                return Focus.of("600519.SH", "贵州茅台");
            }

            @Override
            public Map<String, String> segments(String periodLabel, LocalDate tradeDate, Focus focus) {
                String date = tradeDate.toString();
                return Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL,
                        ExpertInputPack.technical(focus.code(), focus.name(), date, null, List.of()),
                        AnalysisOrchestrateExe.EXPERT_INTEL,
                        ExpertInputPack.intel(focus.code(), focus.name(), date, null),
                        AnalysisOrchestrateExe.EXPERT_RISK,
                        ExpertInputPack.risk(focus.code(), focus.name(), date, List.of()),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST,
                        ExpertInputPack.specialist(focus.code(), focus.name(), date, List.of()));
            }
        };
    }

    private static ReportScheduler scheduler(MutableClock clock, TradingCalendar calendar,
                                             StubReports reports, StubSchedule schedule,
                                             StubUsers users, AnalysisOrchestrateExe orchestrator,
                                             List<Capture> captures) {
        return new ReportScheduler(clock, Optional.of(new TradingDayProbe(clock, calendar,
                        () -> Optional.empty())),
                reports, orchestrator, new ReportRenderExe(), degradedInputs(),
                schedule, users, FactorRegistry.withBuiltinDefaults(),
                StrategyRegistry.withBuiltinDefaults(),
                (userId, request, source, force) -> {
                    captures.add(new Capture(userId, Map.copyOf(request), source, force));
                    return "runid" + captures.size();
                },
                true, "test-model");
    }

    /** 挖掘提交捕获。 */
    record Capture(long userId, Map<String, Object> request, String source, boolean force) {
    }

    // ---------------------------------------------------------------- ① 日历跳过

    @Test
    void nonTradingDaySkipsAllPeriods() {
        MutableClock clock = new MutableClock(MORNING_0905);
        StubReports reports = new StubReports();
        StubSchedule schedule = new StubSchedule();
        AtomicInteger decisions = new AtomicInteger();
        List<Capture> captures = new ArrayList<>();
        // 权威日历不含当日 → NOT_TRADING（M1 探针语义）
        ReportScheduler scheduler = scheduler(clock, () -> Optional.of(Set.of()), reports,
                schedule, new StubUsers(List.of(adminWithId(1L))),
                stubOrchestrator(decisions, new AtomicReference<>()), captures);

        scheduler.runOnce();

        assertThat(decisions.get()).isZero();
        assertThat(reports.byKey).isEmpty();
        assertThat(captures).isEmpty();   // 挖掘默认 disabled：连提交也不发生
    }

    // ---------------------------------------------------------------- ② 降级生成

    @Test
    void missingDataPacksStillGenerateMorningReportWithHonestCoverage() {
        MutableClock clock = new MutableClock(MORNING_0905);
        StubReports reports = new StubReports();
        StubSchedule schedule = new StubSchedule();
        AtomicInteger decisions = new AtomicInteger();
        AtomicReference<String> technicalSeg = new AtomicReference<>();
        ReportScheduler scheduler = scheduler(clock, () -> Optional.of(Set.of(WEDNESDAY)),
                reports, schedule, new StubUsers(List.of(adminWithId(1L))),
                stubOrchestrator(decisions, technicalSeg), new ArrayList<>());

        scheduler.runOnce();

        // 降级不跳过：报告照常生成
        assertThat(decisions.get()).isEqualTo(1);   // 11:35 午盘窗未到，只有盘前一轮
        Report morning = reports.byKey.get(Report.PERIOD_MORNING + "|" + WEDNESDAY);
        assertThat(morning).isNotNull();
        assertThat(morning.periodLabel()).isEqualTo("盘前");
        assertThat(morning.title()).contains("盘前").contains("600519.SH");
        assertThat(morning.contentHtml()).isNotBlank();

        // 输入包缺失 → 「（缺失）」占位（降级而非造数）
        assertThat(technicalSeg.get()).contains(ExpertInputPack.MISSING);

        // provenance 聚合：coverage=四专家均值、confidence=专家最低、model/riskNotice 固定
        Provenance provenance = morning.provenance();
        assertThat(provenance.dataCoverage()).isEqualTo(0.5);
        assertThat(provenance.confidence()).isEqualTo("LOW");
        assertThat(provenance.model()).isEqualTo("test-model");
        assertThat(provenance.riskNotice()).isEqualTo(ReportScheduler.RISK_NOTICE);
        assertThat(provenance.generatedAt()).isEqualTo(MORNING_0905);
        // 报告正文渲染披露五元组（覆盖率 50%）
        assertThat(morning.contentHtml()).contains("50%");
    }

    // ---------------------------------------------------------------- ③ 幂等复用 + 盘后钩子

    @Test
    void idempotentReuseAcrossTicksAndPipelineCloseHook() {
        MutableClock clock = new MutableClock(MORNING_0905);
        StubReports reports = new StubReports();
        StubSchedule schedule = new StubSchedule();
        AtomicInteger decisions = new AtomicInteger();
        ReportScheduler scheduler = scheduler(clock, () -> Optional.of(Set.of(WEDNESDAY)),
                reports, schedule, new StubUsers(List.of(adminWithId(1L))),
                stubOrchestrator(decisions, new AtomicReference<>()), new ArrayList<>());

        scheduler.runOnce();   // 盘前生成
        scheduler.runOnce();   // 同日重触发：复用不重生成
        assertThat(decisions.get()).isEqualTo(1);
        assertThat(reports.insertCalls).isEqualTo(1);

        // 盘后档挂 M1 管道完成信号：非盘后管道不触发
        scheduler.onPipelineSucceeded("pre-market", WEDNESDAY);
        assertThat(reports.findByPeriodAndTradeDate(Report.PERIOD_CLOSE, WEDNESDAY)).isEmpty();

        // 盘后管道 SUCCEEDED → close 报告生成；重复回调幂等
        scheduler.onPipelineSucceeded("post-market", WEDNESDAY);
        Report close = reports.findByPeriodAndTradeDate(Report.PERIOD_CLOSE, WEDNESDAY).orElse(null);
        assertThat(close).isNotNull();
        assertThat(close.periodLabel()).isEqualTo("盘后");
        int decisionsAfterClose = decisions.get();
        scheduler.onPipelineSucceeded("post-market", WEDNESDAY);
        assertThat(decisions.get()).isEqualTo(decisionsAfterClose);
        assertThat(reports.findByPeriodAndTradeDate(Report.PERIOD_CLOSE, WEDNESDAY))
                .contains(close);
    }

    // ---------------------------------------------------------------- ④ 周度挖掘窗口

    @Test
    void weeklyMiningTriggersOnceOnConfiguredWeekday() {
        MutableClock clock = new MutableClock(MORNING_0905);
        StubReports reports = new StubReports();
        StubSchedule schedule = new StubSchedule();
        schedule.enabled = true;
        schedule.weekday = 2;   // 周三（V23 域 0=周一）
        AtomicInteger decisions = new AtomicInteger();
        List<Capture> captures = new ArrayList<>();
        ReportScheduler scheduler = scheduler(clock, () -> Optional.of(Set.of(WEDNESDAY)),
                reports, schedule, new StubUsers(List.of(adminWithId(1L))),
                stubOrchestrator(decisions, new AtomicReference<>()), captures);

        scheduler.runOnce();
        scheduler.runOnce();   // 同日第二轮：留痕命中，不重复发起

        assertThat(captures).hasSize(1);
        Capture capture = captures.get(0);
        assertThat(capture.userId()).isEqualTo(1L);   // 借首个 ACTIVE ADMIN
        assertThat(capture.source()).isEqualTo("scheduled");
        assertThat(capture.force()).isFalse();
        assertThat(capture.request().get("asset_type")).isEqualTo("stock");
        assertThat(capture.request().get("budget_profile")).isEqualTo("balanced");
        assertThat(capture.request().get("strategy_ids")).isEqualTo(List.of("ma_golden_cross"));
        @SuppressWarnings("unchecked")
        List<String> factorNames = (List<String>) capture.request().get("factor_names");
        assertThat(factorNames).isNotEmpty();
        assertThat(factorNames.size()).isLessThanOrEqualTo(48);
        assertThat(schedule.triggered).isEqualTo(WEDNESDAY);
    }

    @Test
    void weeklyMiningSkipsWhenWeekdayMismatchOrOtherDay() {
        MutableClock clock = new MutableClock(MORNING_0905);
        StubSchedule schedule = new StubSchedule();
        schedule.enabled = true;
        schedule.weekday = 4;   // 周五 ≠ 周三
        List<Capture> captures = new ArrayList<>();
        ReportScheduler scheduler = scheduler(clock, () -> Optional.of(Set.of(WEDNESDAY)),
                new StubReports(), schedule, new StubUsers(List.of(adminWithId(1L))),
                stubOrchestrator(new AtomicInteger(), new AtomicReference<>()), captures);

        scheduler.runOnce();

        assertThat(captures).isEmpty();
        assertThat(schedule.triggered).isNull();
    }

    // ---------------------------------------------------------------- ⑤ UNIQUE 冲突归复用

    @Test
    void uniqueConflictOnInsertIsTreatedAsReuseNotFailure() {
        MutableClock clock = new MutableClock(MORNING_0905);
        StubReports reports = new StubReports();
        reports.insertConflictsUnique = true;
        AtomicInteger decisions = new AtomicInteger();
        List<Capture> captures = new ArrayList<>();
        ReportScheduler scheduler = scheduler(clock, () -> Optional.of(Set.of(WEDNESDAY)),
                reports, new StubSchedule(), new StubUsers(List.of(adminWithId(1L))),
                stubOrchestrator(decisions, new AtomicReference<>()), captures);

        assertThatNoException().isThrownBy(scheduler::runOnce);
        // 编排已发生但并发落库撞 UNIQUE：不抛出、不留半份记录（下轮复用语义）
        assertThat(decisions.get()).isEqualTo(1);
        assertThat(reports.insertCalls).isZero();
        assertThat(reports.byKey).isEmpty();
    }

    // ---------------------------------------------------------------- ⑥ 票05：五元组 fail-closed

    @Test
    void provenanceIncompleteFailsClosedBeforeInsert() {
        // 全缺：逐一列出缺失字段（域内固定词表如实列出，safe() 白名单剥中文故不套用）
        BizException thrown = assertThrows(BizException.class,
                () -> ReportScheduler.assertCompleteProvenance(
                        new Provenance(null, null, null, null, null)));
        assertThat(thrown.getErrCode()).isEqualTo(ReportErrors.PARAM_INVALID);
        assertThat(thrown.getMessage())
                .contains("数据覆盖率").contains("置信度").contains("生成时间")
                .contains("模型标识").contains("风险提示");

        // 部分缺：coverage/confidence 缺（专家全缺场景）同样拒绝
        assertThatThrownBy(() -> ReportScheduler.assertCompleteProvenance(
                new Provenance(null, null, Instant.now(), "m", ReportScheduler.RISK_NOTICE)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("数据覆盖率")
                .hasMessageContaining("置信度");

        // 完整五元组：放行
        assertThatNoException().isThrownBy(() -> ReportScheduler.assertCompleteProvenance(
                new Provenance(0.5, "LOW", Instant.now(), "m", ReportScheduler.RISK_NOTICE)));
    }

    // ---------------------------------------------------------------- ⑦ 票05：推送挂载（幂等不重推）

    @Test
    void notifyHookFiresOncePerStoredReportAndNotOnReuse() {
        MutableClock clock = new MutableClock(MORNING_0905);
        StubReports reports = new StubReports();
        StubSchedule schedule = new StubSchedule();
        AtomicInteger decisions = new AtomicInteger();
        ReportScheduler scheduler = scheduler(clock, () -> Optional.of(Set.of(WEDNESDAY)),
                reports, schedule, new StubUsers(List.of(adminWithId(1L))),
                stubOrchestrator(decisions, new AtomicReference<>()), new ArrayList<>());

        // 挂上记录型推送执行器（订阅命中：7 号用户偏好 email）
        ReportNotifyExeTest.RecordingDispatcher dispatcher = new ReportNotifyExeTest.RecordingDispatcher();
        ReportNotifyExeTest.StubUserValues userValues = new ReportNotifyExeTest.StubUserValues();
        userValues.subscribed = List.of(7L);
        ReportNotifyExeTest.StubSettings settings = new ReportNotifyExeTest.StubSettings();
        settings.values = Map.of(ReportNotifyExe.KEY_CHANNELS, "email");
        scheduler.reportNotifier = new ReportNotifyExe(userValues, settings, dispatcher, "");

        scheduler.runOnce();   // 盘前生成 → 推送一次
        scheduler.runOnce();   // 同日重触发：复用分支不重推
        assertThat(dispatcher.calls).hasSize(1);
        assertThat(dispatcher.calls.getFirst().title()).startsWith("盘前 AI 日报 · ");
        assertThat(dispatcher.calls.getFirst().message())
                .contains("详情：/ai/daily?report=")
                .contains("风险提示：");
        assertThat(decisions.get()).isEqualTo(1);   // 复用分支：不编排、不重推
    }

    @Test
    void notifyHookAbsentOrFailingNeverBreaksGeneration() {
        MutableClock clock = new MutableClock(MORNING_0905);
        StubReports reports = new StubReports();
        AtomicInteger decisions = new AtomicInteger();
        ReportScheduler scheduler = scheduler(clock, () -> Optional.of(Set.of(WEDNESDAY)),
                reports, new StubSchedule(), new StubUsers(List.of(adminWithId(1L))),
                stubOrchestrator(decisions, new AtomicReference<>()), new ArrayList<>());
        // notifier 未装配（单测默认 null）：生成照常落库
        scheduler.runOnce();
        assertThat(reports.byKey).hasSize(1);

        // notifier 抛错（防御面）：通知被吞、报告已落库不受影响
        ReportNotifyExeTest.RecordingDispatcher dispatcher = new ReportNotifyExeTest.RecordingDispatcher();
        dispatcher.throwOnDispatch = new IllegalStateException("push down");
        ReportNotifyExe boom = new ReportNotifyExe(new ReportNotifyExeTest.StubUserValues(),
                new ReportNotifyExeTest.StubSettings(), dispatcher, "");
        scheduler.reportNotifier = boom;
        assertThatNoException().isThrownBy(
                () -> scheduler.generateIfAbsent(Report.PERIOD_MIDDAY, WEDNESDAY));
        assertThat(reports.findByPeriodAndTradeDate(Report.PERIOD_MIDDAY, WEDNESDAY)).isPresent();
    }
}
