package com.cosine.stock.app.ai;

import com.cosine.stock.app.notify.executor.NotifyDispatchExe;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.client.exception.ReportErrors;
import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.domain.report.Report;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * AI 日报订阅推送执行器（票 M5-05）：报告落库成功后（票04 调度链挂载）按
 * 「订阅用户集合 × 渠道类型偏好」尽力而为分发——推送失败/路由缺失只 WARN 留痕，
 * 绝不阻断调度链（{@link #notify} 契约：不向调用方抛出）。
 *
 * <p><b>订阅面</b>（V26 注册，设置中心通用端点读写）：
 * <ul>
 *   <li>{@code report.subscribe.enabled}（BOOL，default false）：显式 opt-in——订阅
 *       集合按 user_config_values 显式 true 行查询（{@link
 *       UserConfigValueRepository#findUserIdsByValue}），不做 SYSTEM 层全局放量；</li>
 *   <li>{@code report.subscribe.channels}（STRING，default web）：渠道类型偏好，
 *       逗号分隔多选，合法值 = {@link #CHANNEL_WEB}（仅站内报告页阅读，不外推）+
 *       M3 {@link ChannelType} 枚举码。经 {@link SettingResolveQryExe} 优先级链即时
 *       解析（改即生效）；未知值 WARN 丢弃（safe() 回显），全未知/仅 web → 不外推。</li>
 * </ul>
 *
 * <p><b>分发面</b>：复用 M3 {@link NotifyDispatchExe}（REPORT_READY 路由承载实际渠道
 * 实例与免打扰/节流/secret 合并，本类不重造渠道投递），渠道类型过滤由其票05 变体
 * 承担。路由不存在 → sent=false 空结果 → WARN 留痕。
 *
 * <p><b>推送体</b>（纯文本拼装，DSA report_brief.j2 信息结构移植，不引模板引擎）：
 * 详情链接 + brief 摘要段（信号分布计数 + 核心结论首行）+ 尾部风险提示一句
 * （§10.8「免责声明无论是否商业化都应有」；provenance.riskNotice 缺失时回落
 * {@link ReportScheduler#RISK_NOTICE} 固定文案）。正文零密钥/零内部堆栈：动态文本
 * 仅 LLM 结论首行（截断）与服务端自产 id，未知渠道值经 {@link ReportErrors#safe}。
 */
@Component
public class ReportNotifyExe {

    private static final Logger log = LoggerFactory.getLogger(ReportNotifyExe.class);

    /** V26 注册键：日报推送订阅开关（BOOL，USER scope）。 */
    public static final String KEY_ENABLED = "report.subscribe.enabled";
    /** V26 注册键：渠道类型偏好（STRING 逗号分隔，USER scope）。 */
    public static final String KEY_CHANNELS = "report.subscribe.channels";
    /** 渠道偏好特殊值「web」：仅站内报告页阅读，不外推（V26 default）。 */
    public static final String CHANNEL_WEB = "web";

    /** 核心结论首行截断护栏（IM 消息体积；模型首句约定 ≤30 字，此处上限放大到 100）。 */
    static final int CORE_CONCLUSION_MAX = 100;

    private final UserConfigValueRepository userValues;
    private final SettingResolveQryExe settings;
    private final NotifyDispatchExe dispatcher;
    private final String webBaseUrl;

    public ReportNotifyExe(UserConfigValueRepository userValues,
                           SettingResolveQryExe settings,
                           NotifyDispatchExe dispatcher,
                           @Value("${app.ai.report.web-base-url:}") String webBaseUrl) {
        this.userValues = userValues;
        this.settings = settings;
        this.dispatcher = dispatcher;
        this.webBaseUrl = webBaseUrl == null ? "" : webBaseUrl.trim();
    }

    /**
     * 报告落库成功后的推送入口（票04 调度链挂载；幂等复用/UNIQUE 冲突分支不经过
     * 此处 = 不重推）。契约：任何异常内部消化为 WARN，绝不向调用方抛出。
     *
     * @param report 已落库日报（域产物）
     * @param wire   编排结构化产物（brief 摘要来源；null 时推送体只有链接 + 免责声明）
     */
    public void notify(Report report, AnalysisReport wire) {
        if (report == null) {
            return;
        }
        try {
            dispatchToSubscribers(report, wire);
        } catch (RuntimeException e) {
            log.warn("report notify failed (best-effort): period={} tradeDate={} err={}",
                    report.period(), report.tradeDate(), e.getMessage());
        }
    }

    /** 订阅用户集合 × 每用户渠道偏好 → 逐人分发；单用户失败不影响他人。 */
    private void dispatchToSubscribers(Report report, AnalysisReport wire) {
        List<Long> subscribers = userValues.findUserIdsByValue(KEY_ENABLED, "true");
        if (subscribers.isEmpty()) {
            log.debug("report notify: no subscribers, skip");
            return;
        }
        String title = titleOf(report);
        String message = messageOf(report, wire);
        for (Long userId : subscribers) {
            if (userId == null || userId <= UserConfigValueRepository.SYSTEM_USER_ID) {
                continue;
            }
            try {
                pushOne(userId, title, message);
            } catch (RuntimeException e) {
                log.warn("report notify to user {} failed (best-effort): {}", userId, e.getMessage());
            }
        }
    }

    /** 单用户推送：偏好解析（空/仅 web → 不外推）→ REPORT_READY 路由过滤分发。 */
    private void pushOne(long userId, String title, String message) {
        Set<ChannelType> wanted = subscribedChannels(userId);
        if (wanted.isEmpty()) {
            log.debug("report notify skip: user={} no external channel subscribed (web-only)", userId);
            return;
        }
        NotifyDispatchExe.Outcome outcome =
                dispatcher.dispatch(userId, EventType.REPORT_READY, title, message, wanted);
        if (outcome.sent()) {
            log.info("report notify dispatched: user={} channels={}", userId, outcome.channels());
            return;
        }
        if (outcome.throttled() || outcome.deferred()) {
            log.debug("report notify aggregated/deferred by route policy: user={} throttled={} deferred={}",
                    userId, outcome.throttled(), outcome.deferred());
            return;
        }
        // 路由不存在/停用/渠道全不命中：WARN 留痕不阻断（推送是尽力而为面）
        log.warn("report notify not delivered: user={} wanted={} routeResults={}",
                userId, wanted, outcome.channels());
    }

    /**
     * 每用户渠道类型偏好（配置中心优先级链即时解析）。合法值 = web + ChannelType 枚举；
     * 未知/非法值 WARN 丢弃（safe() 回显，不阻断其余 token）——偏好是尽力而为面，
     * fail-open 于解析、投递仍走路由 fail-closed。
     */
    private Set<ChannelType> subscribedChannels(long userId) {
        String raw;
        try {
            raw = settings.resolve(userId, KEY_CHANNELS).value();
        } catch (RuntimeException e) {
            log.warn("report subscribe channels resolve failed, user={} treated as web-only: {}",
                    userId, e.getMessage());
            return Set.of();
        }
        Set<ChannelType> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String token : raw.split("[,，、;；\\s]+")) {
            String value = token.trim().toLowerCase(Locale.ROOT);
            if (value.isEmpty() || CHANNEL_WEB.equals(value)) {
                continue;
            }
            try {
                out.add(ChannelType.from(value));
            } catch (RuntimeException e) {
                log.warn("report subscribe channels: unknown channel '{}' dropped for user={} "
                        + "(legal: web/feishu_webhook/wecom_webhook/generic_webhook/email)",
                        ReportErrors.safe(value), userId);
            }
        }
        return out;
    }

    // ─────────────────────────────────────────────── 推送体拼装（纯函数可测）

    /** 标题：{时段中文} AI 日报 · {trade_date}（时段编码脏值回落原样编码，不抛出）。 */
    static String titleOf(Report report) {
        String label;
        try {
            label = report.periodLabel();
        } catch (RuntimeException e) {
            label = String.valueOf(report.period());
        }
        return label + " AI 日报 · " + (report.tradeDate() == null ? "-" : report.tradeDate());
    }

    /**
     * 推送正文：详情链接 + brief 摘要段（DSA report_brief.j2 信息结构移植：信号分布
     * 计数 + 核心结论首行）+ 尾部风险提示一句（§10.8 免责声明）。纯文本拼装。
     */
    String messageOf(Report report, AnalysisReport wire) {
        StringBuilder sb = new StringBuilder();
        sb.append("详情：").append(detailLink(webBaseUrl, report.id())).append('\n');
        String brief = briefOf(wire);
        if (!brief.isEmpty()) {
            sb.append(brief).append('\n');
        }
        sb.append("风险提示：").append(riskNoticeOf(report));
        return sb.toString();
    }

    /**
     * 详情页路由链接（票03 extensions 页 /ai/daily）：web-base-url 可选前缀（尾斜杠
     * 归一）+ 页面路由 + {@code ?report={id}} 深链参数（页面当前列表态自读、参数预留
     * ——日报列表 trade_date DESC，新落库报告即列表首位）。id 为服务端自产 hex，
     * 零注入面。
     */
    static String detailLink(String webBaseUrl, String reportId) {
        String base = webBaseUrl == null ? "" : webBaseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/ai/daily" + (reportId == null || reportId.isBlank()
                ? "" : "?report=" + reportId);
    }

    /**
     * brief 摘要段：信号分布计数（买/观/卖，复用 {@link ReportRenderExe#signalCount}
     * 口径：「无」/占位不计）+ 核心结论首行（换行截断 + 100 字护栏）。
     * wire 缺失/段落缺失 → 对应行缺省（不产「（缺失）」噪音——摘要非披露面）。
     */
    static String briefOf(AnalysisReport wire) {
        if (wire == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        AnalysisReport.SignalDistribution dist = wire.signalDistribution();
        if (dist != null) {
            sb.append("信号分布：看多 ").append(ReportRenderExe.signalCount(dist.buy()))
                    .append(" · 观望 ").append(ReportRenderExe.signalCount(dist.watch()))
                    .append(" · 看空 ").append(ReportRenderExe.signalCount(dist.sell()));
        }
        String core = firstLine(wire.dashboard() == null ? null : wire.dashboard().coreConclusion());
        if (!core.isEmpty()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append("核心结论：").append(core);
        }
        return sb.toString();
    }

    /** 首个非空行 + 截断护栏（截断加 … 尾注）。 */
    static String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        for (String line : text.split("\r?\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                return trimmed.length() <= CORE_CONCLUSION_MAX
                        ? trimmed : trimmed.substring(0, CORE_CONCLUSION_MAX) + "…";
            }
        }
        return "";
    }

    /** 免责声明：provenance.riskNotice 优先（如实披露面），缺失回落报告级固定文案。 */
    static String riskNoticeOf(Report report) {
        if (report.provenance() != null
                && report.provenance().riskNotice() != null
                && !report.provenance().riskNotice().isBlank()) {
            return report.provenance().riskNotice().trim();
        }
        return ReportScheduler.RISK_NOTICE;
    }
}
