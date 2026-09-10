package com.cosine.stock.app.event;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.AgentErrors;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.event.EventRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;
import io.agentscope.core.util.JsonSchemaUtils;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 事件影响 AI 分析（票 M8-02，spec Q3）：**轻量单轮**结构化 LLM（不复用 M5
 * 四专家 fan-out——事件是单点问题），分析对象=事件详情 + 可用市场面摘要。
 * 结果落 {@code event_analyses}（UNIQUE(event_id) 幂等复用，M5 reports 同款）
 * + §10.7 披露五元组（provenance：coverage=事件面固定 0.3 诚实口径）。LLM 未
 * 配置 fail-closed（EVT-LLM 引导）；结构化绑定失败 → 降级 verdict 不抛。
 *
 * <p><b>2.0.2 schema 串行预热</b>：沿 ExpertAnalyst 模式——启动期唯一一次经共享
 * SchemaGenerator 生成 {@link EventVerdict} schema，运行期走
 * {@code call(msgs, JsonNode, ctx)} 重载完全绕开（#2796）。
 */
@Component
public class EventAnalysisExe {

    private static final Logger log = LoggerFactory.getLogger(EventAnalysisExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(150);

    /** §10.7 固定风险提示尾文案（verdict 缺失时兜底）。 */
    public static final String RISK_NOTICE =
            "以上为基于公开事件规则的 AI 推演，不构成投资建议；市场有风险，决策需独立判断。";

    /** 事件域 LLM 未配置/失败错误码（400 缺省面——注册表免登记）。 */
    public static final String EVT_LLM = "EVT-LLM";

    private final EventCalendarQryExe calendarQry;
    private final TradingCalendar calendar;
    private final Supplier<Optional<String>> fuyaoKey;
    private final Model model;
    private final String modelName;
    private final EventRepository events;
    private final String aiKey;
    private final String aiBaseUrl;

    private ReActAgent agent;
    private volatile JsonNode warmedSchema;
    private final Object schemaLock = new Object();

    @org.springframework.beans.factory.annotation.Autowired
    public EventAnalysisExe(EventCalendarQryExe calendarQry, TradingCalendar calendar,
                            FuyaoClient fuyao, ObjectProvider<Model> modelProvider,
                            EventRepository events,
                            @Value("${FUYAO_API_KEY:}") String fuyaoApiKey,
                            @Value("${AI_API_KEY:}") String aiKey,
                            @Value("${AI_BASE_URL:}") String aiBaseUrl,
                            @Value("${AI_MODEL_NAME:unknown}") String modelName) {
        this(calendarQry, calendar, fuyao, modelProvider.getIfAvailable(), events,
                keySupplier(fuyaoApiKey), aiKey, aiBaseUrl, modelName);
    }

    EventAnalysisExe(EventCalendarQryExe calendarQry, TradingCalendar calendar,
                     FuyaoClient fuyao, Model model, EventRepository events,
                     Supplier<Optional<String>> fuyaoKey, String aiKey, String aiBaseUrl,
                     String modelName) {
        this.calendarQry = calendarQry;
        this.calendar = calendar;
        this.model = model;
        this.events = events;
        this.fuyaoKey = fuyaoKey;
        this.aiKey = aiKey;
        this.aiBaseUrl = aiBaseUrl;
        this.modelName = modelName;
    }

    private static Supplier<Optional<String>> keySupplier(String key) {
        return () -> Optional.ofNullable(key == null || key.isBlank() ? null : key);
    }

    @PostConstruct
    void buildAgent() {
        if (model == null) {
            log.info("event analysis: model bean absent — analyze 端点将 fail-closed（AI 未配置）");
            return;
        }
        this.agent = ReActAgent.builder()
                .name("event-analyst")
                .sysPrompt(SYS_PROMPT)
                .model(model)
                .maxIters(3)
                .build();
    }

    /** 启动期 schema 串行预热（ExpertAnalyst 同款；幂等）。 */
    @PostConstruct
    public JsonNode warmUpSchema() {
        JsonNode node = warmedSchema;
        if (node != null) {
            return node;
        }
        synchronized (schemaLock) {
            if (warmedSchema == null) {
                warmedSchema = JSON.valueToTree(JsonSchemaUtils.generateSchemaFromClass(EventVerdict.class));
            }
            return warmedSchema;
        }
    }

    static final String SYS_PROMPT = """
            你是量化交易工作台内的财经事件影响分析师。给定一个财经事件（披露窗口/议息/政策等）
            与可用市场面，输出结构化影响评估。要求：
            1. direction 只能取：利好 / 利空 / 中性（对 A 股大盘或事件直接作用对象）。
            2. intensity 为 1-5 整数（5 影响最强）；证据不足时给 2 以下并降低 confidence。
            3. beneficiary_sectors / adverse_sectors 各不超过 4 个板块名（中文短语）。
            4. logic_chain 一段话讲清「事件 → 传导路径 → 影响对象」；不编造具体数据。
            5. confidence 自评 LOW/MEDIUM/HIGH：仅当事件与市场面信息齐备才给 MEDIUM 以上。
            6. 全文简体中文；体现「不构成投资建议」的谨慎立场。
            """;

    /** 分析结果：reused=命中既有（幂等复用）；verdictDegraded=结构化失败降级面。 */
    public record AnalysisDone(boolean reused, boolean verdictDegraded,
                               EventRepository.AnalysisRow row) {
    }

    /**
     * 分析并落库（幂等）：已有分析直接复用返回（零 LLM 调用）；否则单轮 LLM →
     * 结构化 verdict → 五元组 provenance → 落库。UNIQUE 冲突归复用（并发双击防护）。
     */
    public AnalysisDone analyze(String eventId) {
        Optional<EventRepository.AnalysisRow> existing = events.findAnalysis(eventId);
        if (existing.isPresent()) {
            return new AnalysisDone(true, false, existing.get());
        }
        EventRepository.EventRow event = calendarQry.findById(eventId)
                .orElseThrow(() -> new BizException(AgentErrors.SESSION_NOT_FOUND,
                        "事件不存在: " + SafeEcho.sanitize(eventId)));
        // 显式 env 检查先行：agentscope starter 在 AI_* 缺失时也会装配空 key Model bean，
        // 不拦住会真发 HTTP 重试 60s 才失败（FlowTest 实测）
        if (!ModelFactory.isConfigured(aiKey, aiBaseUrl, modelName)) {
            throw new BizException(AgentErrors.ORCHESTRATION_FAILED,
                    "AI 未配置（AI_API_KEY/AI_BASE_URL/AI_MODEL_NAME），无法生成事件影响分析");
        }
        String userSegment = buildUserSegment(event);
        JsonNode schema = warmUpSchema();
        EventVerdict verdict;
        String rawText;
        try {
            Msg reply = agent.call(List.of(new UserMessage(userSegment)), schema,
                            RuntimeContext.empty())
                    .block(CALL_TIMEOUT);
            rawText = SafeEcho.sanitize(reply == null ? "" : reply.getTextContent());
            verdict = toVerdict(reply, rawText);
        } catch (RuntimeException e) {
            log.warn("event analysis call failed: {}", SafeEcho.sanitize(e.toString()));
            throw new BizException(EVT_LLM, "事件分析生成失败：" + SafeEcho.sanitize(
                    String.valueOf(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())));
        }
        String verdictJson;
        String provenanceJson;
        try {
            verdictJson = JSON.writeValueAsString(verdict);
            provenanceJson = JSON.writeValueAsString(provenance(verdict));
        } catch (Exception e) {
            throw new BizException(EVT_LLM, "分析结果序列化失败");
        }
        try {
            events.insertAnalysis(eventId, verdictJson, provenanceJson);
        } catch (DataIntegrityViolationException e) {
            // 并发双击：另一请求已落库 → 归复用
            return new AnalysisDone(true, false, events.findAnalysis(eventId).orElse(null));
        }
        return new AnalysisDone(false, verdict.degraded, events.findAnalysis(eventId).orElse(null));
    }

    /** prompt 组装：事件详情 + 可用市场面摘要（不可用项如实标注）。 */
    String buildUserSegment(EventRepository.EventRow event) {
        StringBuilder sb = new StringBuilder();
        sb.append("事件：").append(event.title()).append('\n');
        sb.append("类型：").append(event.kind()).append("（作用对象：")
                .append(event.scope() == null ? "未指明" : event.scope()).append("）\n");
        sb.append("日期：").append(event.startDate()).append(" 至 ").append(event.endDate()).append('\n');
        if (event.note() != null) {
            sb.append("说明：").append(event.note()).append('\n');
        }
        sb.append("可用市场面：交易日历")
                .append(calendar.tradingDays().isPresent() ? "可用" : "不可用")
                .append("；盘前风向标").append(benchmarkAvailable() ? "有数据" : "无数据")
                .append("。其余行情数据未接入本次分析——依据事件性质谨慎推理，不得编造具体数字。\n");
        sb.append("请输出结构化影响评估。");
        return sb.toString();
    }

    private boolean benchmarkAvailable() {
        try {
            return fuyaoKey.get().isPresent();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 结构化成功取 getStructuredData；失败 → 降级 verdict（degraded 面，不抛）。 */
    private EventVerdict toVerdict(Msg reply, String rawText) {
        EventVerdict verdict = null;
        if (reply != null && reply.hasStructuredData()) {
            try {
                verdict = reply.getStructuredData(EventVerdict.class);
            } catch (RuntimeException ex) {
                verdict = null;   // 绑定失败 → 降级
            }
        }
        if (verdict == null) {
            verdict = new EventVerdict();
            verdict.direction = "中性";
            verdict.intensity = 1;
            verdict.logicChain = "结构化输出解析失败，以剥离 think 后原文降级呈现";
            verdict.degraded = true;
            verdict.rawText = rawText;
        }
        if (verdict.riskNotice == null || verdict.riskNotice.isBlank()) {
            verdict.riskNotice = RISK_NOTICE;
        }
        return verdict;
    }

    /** §10.7 五元组：coverage=事件面固定 0.3（事件事实+规则，无个股行情面）——诚实口径。 */
    private Map<String, Object> provenance(EventVerdict verdict) {
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("data_coverage", 0.3);
        provenance.put("confidence", verdict.normalizedConfidence());
        provenance.put("generated_at", Instant.now().toString());
        provenance.put("model", modelName);
        provenance.put("risk_notice", verdict.riskNotice == null ? RISK_NOTICE : verdict.riskNotice);
        return provenance;
    }

    // ── 测试桥（包内可见；真实 LLM 链走 e2e 票05）──

    Map<String, Object> provenanceForTest(EventVerdict verdict) {
        return provenance(verdict);
    }

    EventVerdict toVerdictForTest(Msg reply, String rawText) {
        return toVerdict(reply, rawText);
    }

    String buildUserSegmentForTest(EventRepository.EventRow event) {
        return buildUserSegment(event);
    }
}
