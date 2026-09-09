package com.cosine.stock.app.ai;

import com.cosine.stock.app.notify.executor.NotifyDispatchExe;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.domain.report.Provenance;
import com.cosine.stock.domain.report.Report;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

/**
 * 票 M5-05 订阅推送单测（stub 通知分发面——记录型假实现，票17 接缝同款）：
 * ① 订阅命中 → REPORT_READY 过滤分发 + 推送体形状（链接/信号分布计数/核心结论首行/
 * 免责声明尾注）；② 未配置（无订阅行 / 仅 web 默认）不外推；③ 渠道形状——未知值
 * WARN 丢弃、大小写归一、web 不入过滤集；④ 路由不存在/分发异常 WARN 留痕不抛出。
 */
class ReportNotifyExeTest {

    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 9, 9);
    private static final String RISK = ReportScheduler.RISK_NOTICE;

    // ---------------------------------------------------------------- fixtures

    /** user_config_values stub：仅订阅查询面（JdbcTemplate 置 null 不触碰）。 */
    static final class StubUserValues extends UserConfigValueRepository {
        List<Long> subscribed = List.of();

        StubUserValues() {
            super(null);
        }

        @Override
        public List<Long> findUserIdsByValue(String configKey, String rawValue) {
            return subscribed;
        }
    }

    /** SettingResolveQryExe stub：渠道偏好即时解析（配置链整体替身）。 */
    static final class StubSettings extends SettingResolveQryExe {
        Map<String, String> values = Map.of();
        RuntimeException throwOnResolve;

        StubSettings() {
            super(null, null, null);
        }

        @Override
        public Resolved resolve(long userId, String configKey) {
            if (throwOnResolve != null) {
                throw throwOnResolve;
            }
            return new Resolved(values.getOrDefault(configKey, "web"), "registry_default");
        }
    }

    /** 分发记录器（NotifyDispatchExe 替身：只重载票05 过滤变体）。 */
    static final class RecordingDispatcher extends NotifyDispatchExe {
        record Call(long userId, EventType eventType, String title, String message,
                    Set<ChannelType> channelFilter) {
        }

        final List<Call> calls = new ArrayList<>();
        NotifyDispatchExe.Outcome next = new NotifyDispatchExe.Outcome(true, false, false,
                List.of(new NotifyDispatchExe.ChannelResult(1L, true, null)));
        RuntimeException throwOnDispatch;

        RecordingDispatcher() {
            super(null, null, null, List.of(), Clock.systemDefaultZone());
        }

        @Override
        public Outcome dispatch(long userId, EventType eventType, String title, String message,
                                Set<ChannelType> channelFilter) {
            if (throwOnDispatch != null) {
                throw throwOnDispatch;
            }
            calls.add(new Call(userId, eventType, title, message, channelFilter));
            return next;
        }
    }

    private static Report report(String id) {
        return new Report(id, Report.PERIOD_MORNING, TRADE_DATE, "标题", "<p>正文</p>",
                new Provenance(0.8, "HIGH", Instant.now(), "test-model", RISK), null, null);
    }

    private static AnalysisReport wire() {
        // 信号分布：「无」/「（缺失）」按渲染口径不计 → 看多 2 · 观望 0 · 看空 1
        return new AnalysisReport(TRADE_DATE.toString(), "盘前", "综合总结",
                new AnalysisReport.SignalDistribution("technical,intel", "无", "risk,（缺失）"),
                new AnalysisReport.Dashboard("情报面", "先看多后看空。\n第二行仓位建议（不得进入推送）",
                        "作战计划", "数据视角"),
                null);
    }

    private static ReportNotifyExe exe(StubUserValues userValues, StubSettings settings,
                                       RecordingDispatcher dispatcher, String webBaseUrl) {
        return new ReportNotifyExe(userValues, settings, dispatcher, webBaseUrl);
    }

    // ---------------------------------------------------------------- ① 订阅命中

    @Test
    void subscriberHitDispatchesFilteredPushWithBriefAndDisclaimer() {
        StubUserValues userValues = new StubUserValues();
        userValues.subscribed = List.of(7L);
        StubSettings settings = new StubSettings();
        settings.values = Map.of(ReportNotifyExe.KEY_CHANNELS, "feishu_webhook, email");
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        ReportNotifyExe notifyExe = exe(userValues, settings, dispatcher, "https://wb.example.com/");

        notifyExe.notify(report("rep01"), wire());

        assertThat(dispatcher.calls).hasSize(1);
        RecordingDispatcher.Call call = dispatcher.calls.getFirst();
        assertThat(call.userId()).isEqualTo(7L);
        assertThat(call.eventType()).isEqualTo(EventType.REPORT_READY);
        // 渠道形状：偏好解析为过滤集（web 不入、大小写归一、顺序保持）
        assertThat(call.channelFilter()).containsExactly(ChannelType.FEISHU_WEBHOOK, ChannelType.EMAIL);
        // 标题 = {时段中文} AI 日报 · {trade_date}
        assertThat(call.title()).isEqualTo("盘前 AI 日报 · 2026-09-09");
        // 推送体：详情页路由（base 尾斜杠归一 + /ai/daily 深链参数）+ 信号分布计数
        // + 核心结论首行 + 免责声明尾注
        assertThat(call.message())
                .contains("详情：https://wb.example.com/ai/daily?report=rep01")
                .contains("信号分布：看多 2 · 观望 0 · 看空 1")
                .contains("核心结论：先看多后看空。")
                .contains("风险提示：")
                .contains(RISK);
        // brief 只取核心结论首行（DSA report_brief.j2 信息结构），后续行不进推送
        assertThat(call.message()).doesNotContain("第二行");
        // 安全红线：正文零密钥/零堆栈形态
        assertThat(call.message()).doesNotContain("Exception").doesNotContain("at ");
    }

    // ---------------------------------------------------------------- ② 未配置不推

    @Test
    void noSubscribersNoDispatch() {
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        ReportNotifyExe notifyExe = exe(new StubUserValues(), new StubSettings(),
                dispatcher, "");

        notifyExe.notify(report("rep02"), wire());

        assertThat(dispatcher.calls).isEmpty();
    }

    @Test
    void webOnlyDefaultPreferenceNoExternalDispatch() {
        StubUserValues userValues = new StubUserValues();
        userValues.subscribed = List.of(7L);
        StubSettings settings = new StubSettings();   // 渠道偏好缺省 = 'web'（V26 default）
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        ReportNotifyExe notifyExe = exe(userValues, settings, dispatcher, "");

        notifyExe.notify(report("rep03"), wire());

        assertThat(dispatcher.calls).isEmpty();
    }

    // ---------------------------------------------------------------- ③ 渠道形状

    @Test
    void channelShapeUnknownTokensDroppedValidOnesKept() {
        StubUserValues userValues = new StubUserValues();
        userValues.subscribed = List.of(9L);
        StubSettings settings = new StubSettings();
        // 未知值 bogus!! + 合法值混排：未知 WARN 丢弃（safe() 回显）、EMAIL 大小写归一、web 跳过
        settings.values = Map.of(ReportNotifyExe.KEY_CHANNELS, "web, EMAIL, bogus!!;feishu_webhook");
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        ReportNotifyExe notifyExe = exe(userValues, settings, dispatcher, "");

        notifyExe.notify(report("rep04"), wire());

        assertThat(dispatcher.calls).hasSize(1);
        assertThat(dispatcher.calls.getFirst().channelFilter())
                .containsExactly(ChannelType.EMAIL, ChannelType.FEISHU_WEBHOOK);
    }

    @Test
    void channelsResolveFailureTreatedAsWebOnlyWithoutThrow() {
        StubUserValues userValues = new StubUserValues();
        userValues.subscribed = List.of(7L);
        StubSettings settings = new StubSettings();
        settings.throwOnResolve = new RuntimeException("cfg down");
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        ReportNotifyExe notifyExe = exe(userValues, settings, dispatcher, "");

        assertThatNoException().isThrownBy(() -> notifyExe.notify(report("rep05"), wire()));
        assertThat(dispatcher.calls).isEmpty();
    }

    // ---------------------------------------------------------------- ④ 尽力而为面

    @Test
    void routeMissingReportedAsWarnNotThrown() {
        StubUserValues userValues = new StubUserValues();
        userValues.subscribed = List.of(7L);
        StubSettings settings = new StubSettings();
        settings.values = Map.of(ReportNotifyExe.KEY_CHANNELS, "email");
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        dispatcher.next = new NotifyDispatchExe.Outcome(false, false, false, List.of());
        ReportNotifyExe notifyExe = exe(userValues, settings, dispatcher, "");

        assertThatNoException().isThrownBy(() -> notifyExe.notify(report("rep06"), wire()));
        assertThat(dispatcher.calls).hasSize(1);
    }

    @Test
    void dispatcherFailureSwallowedBestEffort() {
        StubUserValues userValues = new StubUserValues();
        userValues.subscribed = List.of(7L);
        StubSettings settings = new StubSettings();
        settings.values = Map.of(ReportNotifyExe.KEY_CHANNELS, "email");
        RecordingDispatcher dispatcher = new RecordingDispatcher();
        dispatcher.throwOnDispatch = new RuntimeException("webhook 502");
        ReportNotifyExe notifyExe = exe(userValues, settings, dispatcher, "");

        assertThatNoException().isThrownBy(() -> notifyExe.notify(report("rep07"), wire()));
    }

    // ---------------------------------------------------------------- 推送体小件

    @Test
    void detailLinkNormalizesBaseAndFallsBackToRelativePath() {
        assertThat(ReportNotifyExe.detailLink("https://a.example.com/", "r1"))
                .isEqualTo("https://a.example.com/ai/daily?report=r1");
        assertThat(ReportNotifyExe.detailLink("", "r1"))
                .isEqualTo("/ai/daily?report=r1");
        assertThat(ReportNotifyExe.detailLink(null, "r1"))
                .isEqualTo("/ai/daily?report=r1");
        assertThat(ReportNotifyExe.detailLink("", ""))
                .isEqualTo("/ai/daily");
    }

    @Test
    void coreConclusionFirstLineTruncatedAtGuard() {
        String longLine = "x".repeat(ReportNotifyExe.CORE_CONCLUSION_MAX + 40);
        assertThat(ReportNotifyExe.firstLine(longLine))
                .hasSize(ReportNotifyExe.CORE_CONCLUSION_MAX + 1)
                .endsWith("…");
        // 首个非空行胜出；全空白 → 空（摘要行缺省）
        assertThat(ReportNotifyExe.firstLine("  \n \n尾行\n")).isEqualTo("尾行");
        assertThat(ReportNotifyExe.firstLine("  \n \n  \n")).isEmpty();
        assertThat(ReportNotifyExe.firstLine(null)).isEmpty();
    }

    @Test
    void riskNoticeFallsBackToReportLevelConstantWhenProvenanceBlank() {
        Report incomplete = new Report("rep08", Report.PERIOD_CLOSE, TRADE_DATE, "t", "<p>c</p>",
                new Provenance(1.0, "LOW", Instant.now(), "m", " "), null, null);
        assertThat(ReportNotifyExe.riskNoticeOf(incomplete)).isEqualTo(RISK);
    }
}
