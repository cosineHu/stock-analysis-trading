package com.cosine.stock.app.ai.expert;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.ThinkStripper;
import com.cosine.stock.app.mining.MiningRunExe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;
import io.agentscope.core.util.JsonSchemaUtils;
import jakarta.annotation.PostConstruct;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * 单专家执行门面（票 M5-01 ④，tracer bullet）：组 prompt（专家 sysPrompt + 用户数据段）
 * → {@code call(msgs, JsonNode schema, ctx)} → {@code hasStructuredData()} 判定 →
 * {@link ExpertOpinion}。结构化失败不抛——兜底 Opinion（confidence=low、
 * raw=ThinkStripper 后原文）；LLM 调用异常同样降级（错误回显 {@code SafeEcho.sanitize}
 * 风格截断，密钥零进入）。
 *
 * <p><b>2.0.2 schema 并发隐患与预热方案</b>（research §6 / 上游 #2796）：
 * {@code JsonSchemaUtils} 持有静态共享 victools {@code SchemaGenerator}（非线程安全），
 * 且 2.0.2 的 {@code doStructuredCall} 对 {@code call(msgs, Class, ctx)} 每次 call 都
 * 重新生成 schema——单纯启动期预热并不使后续并发安全。故本类在启动期/首用前
 * <b>串行</b>生成一次 {@link ExpertOpinion} schema 并缓存（全应用唯一一次经过共享
 * 生成器），之后所有调用走 {@code call(msgs, JsonNode, ctx)} 重载，运行期完全绕开
 * 共享 SchemaGenerator。升 BOM 吸收 #2796 后可回退 Class 重载（后续票）。
 *
 * <p>并发语义：每专家一个 {@link ExpertAnalyst}（各自 ReActAgent 实例），AgentScope
 * per-(userId,sessionId) 串行门使同专家调用 FIFO 串行、跨专家天然并行（票 02 fan-out
 * 依赖此点）。出口统一经 {@link ThinkStripper} 剥离 think 且不落日志（spec Q5）。
 */
public class ExpertAnalyst {

    /** 与 AiPingQryExe 同码（AI-101）：LLM 未配置引导错误。 */
    public static final String AI_NOT_CONFIGURED = "AI-101";

    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration BLOCK_TIMEOUT = Duration.ofSeconds(150);
    private static final int MAX_ITERS = 3;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 预热缓存：2.0.2 下全应用唯一一次串行经过共享 SchemaGenerator 的产物。 */
    private static volatile JsonNode warmedSchema;
    private static final Object SCHEMA_LOCK = new Object();

    private final String expertId;
    private final ReActAgent agent;

    public ExpertAnalyst(Model model, String expertId, String sysPrompt) {
        this.expertId = expertId == null || expertId.isBlank() ? "unknown" : expertId.trim();
        this.agent = model == null ? null : ReActAgent.builder()
                .name(this.expertId)
                .sysPrompt(sysPrompt == null ? "" : sysPrompt)
                .model(model)
                .maxIters(MAX_ITERS)
                .build();
    }

    /** 启动期 schema 串行预热入口（Spring 场景可由 @PostConstruct 触发；幂等）。 */
    @PostConstruct
    public JsonNode warmUpSchema() {
        JsonNode node = warmedSchema;
        if (node != null) {
            return node;
        }
        synchronized (SCHEMA_LOCK) {
            if (warmedSchema == null) {
                warmedSchema = JSON.valueToTree(JsonSchemaUtils.generateSchemaFromClass(ExpertOpinion.class));
            }
            return warmedSchema;
        }
    }

    /** 异步分析（票 02 fan-out 组合面）。 */
    public Mono<ExpertOpinion> analyzeAsync(String userSegment) {
        if (agent == null) {
            return Mono.error(new BizException(AI_NOT_CONFIGURED,
                    "LLM 未配置：请设置环境变量 AI_API_KEY（及可选 AI_BASE_URL / AI_MODEL_NAME）后重启。"));
        }
        JsonNode schema = warmUpSchema();
        Msg userMsg = new UserMessage(userSegment == null ? "" : userSegment);
        return agent.call(List.of(userMsg), schema, RuntimeContext.empty())
                .timeout(CALL_TIMEOUT)
                .map(this::toOpinion)
                .onErrorResume(e -> Mono.just(callFailedOpinion(SafeEcho.sanitize(String.valueOf(e.getMessage())))));
    }

    /** 阻塞分析（单专家冒烟/顺序编排面）。 */
    public ExpertOpinion analyze(String userSegment) {
        return analyzeAsync(userSegment).block(BLOCK_TIMEOUT);
    }

    public String expertId() {
        return expertId;
    }

    /** 结构化成功取 getStructuredData；hasStructuredData 为假或绑定失败 → 原文兜底。 */
    private ExpertOpinion toOpinion(Msg reply) {
        String cleanText = ThinkStripper.strip(reply == null ? "" : reply.getTextContent());
        ExpertOpinion opinion = null;
        if (reply != null && reply.hasStructuredData()) {
            try {
                opinion = reply.getStructuredData(ExpertOpinion.class);
            } catch (RuntimeException ex) {
                opinion = null;   // 绑定失败（字段非法/JSON 不符）→ 走兜底，不抛
            }
        }
        if (opinion == null) {
            opinion = new ExpertOpinion();
            opinion.expertId = expertId;
            opinion.title = "结构化输出失败（降级原文）";
            opinion.viewpoint = cleanText;
            opinion.confidence = ExpertOpinion.Confidence.LOW.name();
            opinion.dataCoverage = 0.0;
            opinion.risks = List.of("结构化输出解析失败，本条意见以剥离 think 后的原文降级呈现");
            opinion.degraded = true;
        }
        // 出口规范化：置信度归一枚举、覆盖率钳制 0..1；正文/标题再过一道 think 剥离（spec Q5 零残留）
        if (opinion.expertId == null || opinion.expertId.isBlank()) {
            opinion.expertId = expertId;   // 专家身份归门面所有，模型漏填时回填
        }
        opinion.confidence = opinion.confidenceValue().name();
        opinion.dataCoverage = opinion.coverage();
        if (opinion.viewpoint != null) {
            opinion.viewpoint = ThinkStripper.strip(opinion.viewpoint);
        }
        if (opinion.title != null) {
            opinion.title = ThinkStripper.strip(opinion.title);
        }
        opinion.raw = cleanText;
        return opinion;
    }

    /** LLM 调用异常降级：错误回显经 safe() 过滤截断（不留密钥/堆栈/长文本）。 */
    private ExpertOpinion callFailedOpinion(String safeReason) {
        ExpertOpinion opinion = new ExpertOpinion();
        opinion.expertId = expertId;
        opinion.title = "LLM 调用失败（降级）";
        opinion.viewpoint = "（专家调用失败：" + safeReason + "）";
        opinion.confidence = ExpertOpinion.Confidence.LOW.name();
        opinion.dataCoverage = 0.0;
        opinion.risks = List.of("LLM 调用失败，本专家意见缺失");
        opinion.raw = "";
        opinion.degraded = true;
        return opinion;
    }
}
