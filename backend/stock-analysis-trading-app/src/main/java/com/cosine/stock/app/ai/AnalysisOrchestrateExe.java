package com.cosine.stock.app.ai;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.expert.ExpertAnalyst;
import com.cosine.stock.app.ai.expert.ExpertInputPack;
import com.cosine.stock.app.ai.expert.ExpertOpinion;
import com.cosine.stock.app.ai.expert.ExpertPromptAssets;
import com.cosine.stock.app.mining.MiningRunExe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;
import io.agentscope.core.util.JsonSchemaUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.agentscope.core.util.JsonUtils;

/**
 * 四专家 fan-out/fan-in 编排执行器（票 M5-02 ②③，INTEGRATION-PLAN §4.3-A 落地）。
 *
 * <p><b>fan-out 并发语义</b>（research §1 结论）：四专家 = 四个独立 {@link ExpertAnalyst}
 * 实例（各 sysPrompt、共享 Model bean）；AgentScope {@code callGates} 按 (userId,sessionId)
 * 槽位串行——各实例天然并行。{@code Mono.zip} 是 fail-fast（任一 error 即取消其余流），
 * 故每条专家 Mono 先经 {@link #guarded} 包裹：DSA {@code AgentSkillScheduler} 预算切片语义
 * （整批预算 / 专家数 = 单专家超时切片）+ per-expert {@code onErrorResume}——单专家超时/异常
 * 降级为「该视角分析缺失」占位 Opinion（confidence=low、degraded=true），不拖垮整批。
 * 例外：AI-101（LLM 未配置）fail-closed 整批失败给引导，不静默降级四份假意见。
 *
 * <p><b>fan-in</b>：zip 后拼汇总段（四份意见 + 分歧摘要 + 输出要求）→ decision 汇总 call
 * （独立 ReActAgent 实例）→ {@link AnalysisReport} 结构化输出（schema 串行预热缓存，
 * 运行期走 {@code call(msgs, JsonNode, ctx)} 绕开 2.0.2 共享 SchemaGenerator——与票 01
 * {@code ExpertAnalyst} 同方案）。汇总调用失败 fail-closed（AI-102，错误回显
 * {@code SafeEcho.sanitize} 风格），不产半份假报告。
 *
 * <p><b>分歧显式化</b>（DSA {@code src/agent/disagreement.py} 移植）：{@link Disagreement}
 * 按关键词把各专家 viewpoint 分桶（看多/看空/中性，降级意见不参与），归类 conflict_type
 * （DSA 同名分类），方向性分歧时要求 LLM 在 summary 显式列出「分歧点」。
 *
 * <p>可测性：AgentScope Agent 不可 mock——编排面全部依赖函数式接口 {@link ExpertCall} /
 * {@link DecisionCall}（生产装配适配 {@code ExpertAnalyst::analyzeAsync} 与内部 decision
 * agent），单测传 stub 函数即可（票 02 单测零真实 LLM）。密钥零进入：错误回显一律 safe()。
 */
@Component
public class AnalysisOrchestrateExe {

    public static final String EXPERT_TECHNICAL = "technical";
    public static final String EXPERT_INTEL = "intel";
    public static final String EXPERT_RISK = "risk";
    public static final String EXPERT_SPECIALIST = "specialist";
    /** 固定角色层四专家的规范序（DSA 固定角色链移植；synthesis 段与 experts 挂载均按此序）。 */
    public static final List<String> EXPERT_ORDER =
            List.of(EXPERT_TECHNICAL, EXPERT_INTEL, EXPERT_RISK, EXPERT_SPECIALIST);

    /** AI-102：编排参数/决策汇总失败（错误回显经 safe() 过滤截断）。 */
    public static final String AI_ORCHESTRATE_FAILED = "AI-102";

    /** 视角降级占位正文（票 02 指定口径）。 */
    public static final String MISSING_VIEWPOINT = "该视角分析缺失";

    private static final Duration DEFAULT_FANOUT_BUDGET = Duration.ofMinutes(8);
    private static final Duration DECISION_TIMEOUT = Duration.ofSeconds(150);
    private static final int DECISION_MAX_ITERS = 3;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** decision schema 预热缓存：2.0.2 下全应用唯一一次串行经过共享 SchemaGenerator 的产物。 */
    private static volatile JsonNode decisionSchema;
    private static final Object SCHEMA_LOCK = new Object();

    /** 单专家调用面（可测性适配：生产 = {@code ExpertAnalyst::analyzeAsync}）。 */
    @FunctionalInterface
    public interface ExpertCall {
        Mono<ExpertOpinion> call(String userSegment);
    }

    /** decision 汇总调用面（可测性适配：生产 = 内部 ReActAgent + AnalysisReport schema 缓存）。 */
    @FunctionalInterface
    public interface DecisionCall {
        Mono<AnalysisReport> call(String synthesisSegment);
    }

    /** 一次编排请求：标的/交易日/时段 + 四专家数据段（组装自 {@code ExpertInputPack}，票 04 接线）。 */
    public record AnalysisRun(String stockCode, String stockName, String tradeDate, String period,
                              Map<String, String> expertSegments) {
        public AnalysisRun {
            expertSegments = expertSegments == null ? Map.of() : Map.copyOf(expertSegments);
        }
    }

    private final Map<String, ExpertCall> experts;
    private final DecisionCall decisionCall;
    private final Duration fanOutBudget;

    /**
     * Spring 装配：Model bean 缺失<b>或 AI 三变量未配置</b>时各专家/decision 走
     * fail-closed 错误面。
     *
     * <p>[M31 修] 仅判 {@code getIfAvailable() == null} 不够——AI_* env 缺失时
     * agentscope starter 仍装配空 key Model bean（AGENTS.md 已录坑），于是编排链
     * 会真的发 HTTP、connect timeout 后重试，单次约 135s 才失败。盘后管道完成
     * 回调（ReportScheduler.onPipelineSucceeded）在 rerun 请求线程里同步调本类，
     * 一次 rerun 就被拖 4.5 分钟（FlowTest 三处 270s 的实测根因）。故按
     * {@link ModelFactory#isConfigured} 显式前置判定，未配置 → 传 null model
     * （ExpertAnalyst/productionDecision 既有 AI-101 fail-closed 分支立即返回）。
     */
    @Autowired
    public AnalysisOrchestrateExe(ObjectProvider<Model> modelProvider,
                                  @Value("${AI_API_KEY:}") String apiKey,
                                  @Value("${AI_BASE_URL:}") String baseUrl,
                                  @Value("${AI_MODEL_NAME:}") String modelName) {
        this(ModelFactory.isConfigured(apiKey, baseUrl, modelName)
                ? modelProvider.getIfAvailable() : null, DEFAULT_FANOUT_BUDGET);
    }

    /** 生产装配：Model → 四个独立 ExpertAnalyst 实例 + decision ReActAgent（research §1 推论）。 */
    AnalysisOrchestrateExe(Model model, Duration fanOutBudget) {
        this(Map.of(
                        EXPERT_TECHNICAL, new ExpertAnalyst(model, EXPERT_TECHNICAL, ExpertPromptAssets.TECHNICAL_SYSPROMPT)::analyzeAsync,
                        EXPERT_INTEL, new ExpertAnalyst(model, EXPERT_INTEL, ExpertPromptAssets.INTEL_SYSPROMPT)::analyzeAsync,
                        EXPERT_RISK, new ExpertAnalyst(model, EXPERT_RISK, ExpertPromptAssets.RISK_SYSPROMPT)::analyzeAsync,
                        EXPERT_SPECIALIST, new ExpertAnalyst(model, EXPERT_SPECIALIST, ExpertPromptAssets.SPECIALIST_SYSPROMPT)::analyzeAsync),
                productionDecision(model),
                fanOutBudget);
    }

    /** 测试/函数式装配（编排逻辑全部可 stub）。 */
    AnalysisOrchestrateExe(Map<String, ExpertCall> experts, DecisionCall decisionCall, Duration fanOutBudget) {
        for (String id : EXPERT_ORDER) {
            if (experts == null || experts.get(id) == null) {
                throw new BizException(AI_ORCHESTRATE_FAILED, "缺少专家装配: " + id);
            }
        }
        if (decisionCall == null) {
            throw new BizException(AI_ORCHESTRATE_FAILED, "缺少 decision 汇总装配");
        }
        if (fanOutBudget == null || fanOutBudget.isZero() || fanOutBudget.isNegative()) {
            throw new BizException(AI_ORCHESTRATE_FAILED, "fanOutBudget 必须为正时长");
        }
        this.experts = Map.copyOf(experts);
        this.decisionCall = decisionCall;
        this.fanOutBudget = fanOutBudget;
    }

    /**
     * 编排入口：四专家 fan-out（per-expert 预算切片 + onErrorResume 降级）→ Mono.zip 汇合 →
     * decision 汇总（AnalysisReport 结构化）→ 挂载四份意见与权威 tradeDate/period。
     */
    public Mono<AnalysisReport> execute(AnalysisRun run) {
        if (run == null) {
            return Mono.error(new BizException(AI_ORCHESTRATE_FAILED, "缺少编排请求"));
        }
        for (String id : EXPERT_ORDER) {
            String segment = run.expertSegments().get(id);
            if (segment == null || segment.isBlank()) {
                return Mono.error(new BizException(AI_ORCHESTRATE_FAILED, "缺少专家数据段: " + id));
            }
        }
        // DSA AgentSkillScheduler 预算切片：整批预算 / 专家数 = 单专家超时（research §7 移植）
        Duration slice = fanOutBudget.dividedBy(EXPERT_ORDER.size());
        Mono<ExpertOpinion> technical = guarded(run, EXPERT_TECHNICAL, slice);
        Mono<ExpertOpinion> intel = guarded(run, EXPERT_INTEL, slice);
        Mono<ExpertOpinion> risk = guarded(run, EXPERT_RISK, slice);
        Mono<ExpertOpinion> specialist = guarded(run, EXPERT_SPECIALIST, slice);
        return Mono.zip(technical, intel, risk, specialist)
                .flatMap(tuple -> {
                    List<ExpertOpinion> opinions = List.of(tuple.getT1(), tuple.getT2(), tuple.getT3(), tuple.getT4());
                    String synthesis = buildSynthesisSegment(run, opinions);
                    return decisionCall.call(synthesis)
                            .switchIfEmpty(Mono.error(new BizException(AI_ORCHESTRATE_FAILED, "决策汇总空返回")))
                            .map(wire -> attach(run, opinions, wire))
                            // 汇总失败归一在编排边界：BizException 原样透传（AI-101/AI-102），
                            // 其余包 AI-102 + safe() 回显（MiningRunExe 风格，密钥零进入）
                            .onErrorResume(AnalysisOrchestrateExe::toOrchestrateFailure);
                });
    }

    /** 单专家防护链：预算切片超时 → 降级；异常 → 降级（AI-101 配置缺失除外，fail-closed）；空返回 → 降级。 */
    private Mono<ExpertOpinion> guarded(AnalysisRun run, String expertId, Duration slice) {
        return experts.get(expertId).call(run.expertSegments().get(expertId))
                .timeout(slice)
                .switchIfEmpty(Mono.defer(() -> Mono.just(missingViewpoint(expertId, "empty"))))
                .onErrorResume(e -> {
                    if (e instanceof BizException biz && ExpertAnalyst.AI_NOT_CONFIGURED.equals(biz.getErrCode())) {
                        return Mono.error(biz);   // LLM 未配置：整批 fail-closed，给引导而非四份假意见
                    }
                    return Mono.just(missingViewpoint(expertId, SafeEcho.sanitize(String.valueOf(e.getMessage()))));
                });
    }

    /** 视角降级占位 Opinion（票 02 口径：confidence=low、viewpoint=「该视角分析缺失」）。 */
    private static ExpertOpinion missingViewpoint(String expertId, String safeReason) {
        ExpertOpinion opinion = new ExpertOpinion();
        opinion.expertId = expertId;
        opinion.title = "视角缺失（降级）";
        opinion.viewpoint = MISSING_VIEWPOINT;
        opinion.confidence = ExpertOpinion.Confidence.LOW.name();
        opinion.dataCoverage = 0.0;
        opinion.risks = List.of("fan-out 超时或异常，本视角降级：" + safeReason);
        opinion.raw = "";
        opinion.degraded = true;
        return opinion;
    }

    /** decision 汇总段（DSA decision_agent.build_user_message 语义移植：意见证据链 + 分歧摘要 + 输出要求）。 */
    static String buildSynthesisSegment(AnalysisRun run, List<ExpertOpinion> opinions) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 决策汇总任务\n");
        sb.append("- 标的：").append(run.stockCode() == null ? ExpertInputPack.MISSING : run.stockCode());
        if (run.stockName() != null && !run.stockName().isBlank()) {
            sb.append("（").append(run.stockName().trim()).append("）");
        }
        sb.append('\n');
        sb.append("- 交易日：").append(run.tradeDate() == null ? ExpertInputPack.MISSING : run.tradeDate())
                .append(" · 时段：").append(run.period() == null ? ExpertInputPack.MISSING : run.period()).append('\n');
        sb.append("\n## 专家意见（证据链）\n");
        for (ExpertOpinion op : opinions) {
            sb.append("\n### ").append(op == null || op.expertId == null ? ExpertInputPack.MISSING : op.expertId).append('\n');
            if (op == null) {
                sb.append("- ").append(ExpertInputPack.MISSING).append('\n');
                continue;
            }
            sb.append("- 标题：").append(op.title == null ? ExpertInputPack.MISSING : op.title).append('\n');
            sb.append("- 观点：").append(op.viewpoint == null ? ExpertInputPack.MISSING : op.viewpoint).append('\n');
            sb.append("- 置信度：").append(op.confidenceValue()).append(" · 数据覆盖率：").append(op.coverage()).append('\n');
            sb.append("- 风险提示：").append(op.risks == null || op.risks.isEmpty() ? "无" : String.join("；", op.risks)).append('\n');
            if (op.degraded) {
                sb.append("- [降级] 该视角分析缺失或调用失败，汇总时如实披露、不得代拟\n");
            }
        }
        sb.append('\n').append(Disagreement.summarize(opinions));
        sb.append("\n## 输出要求\n");
        sb.append("按系统指令输出结构化 AnalysisReport；tradeDate/period 原样回填：")
                .append(run.tradeDate() == null ? ExpertInputPack.MISSING : run.tradeDate())
                .append(" / ").append(run.period() == null ? ExpertInputPack.MISSING : run.period()).append('\n');
        return sb.toString();
    }

    /** 报告落定：权威 tradeDate/period 覆写 + 文本字段 think 剥离（spec Q5 零残留）+ 意见挂载。 */
    private static AnalysisReport attach(AnalysisRun run, List<ExpertOpinion> opinions, AnalysisReport wire) {
        List<ExpertOpinion> attached = new ArrayList<>();
        for (int i = 0; i < EXPERT_ORDER.size() && i < opinions.size(); i++) {
            ExpertOpinion op = opinions.get(i);
            if (op.expertId == null || op.expertId.isBlank()) {
                op.expertId = EXPERT_ORDER.get(i);   // 专家身份归编排所有（stub/模型漏填回填）
            }
            attached.add(op);
        }
        AnalysisReport.SignalDistribution dist = wire.signalDistribution() == null
                ? new AnalysisReport.SignalDistribution(ExpertInputPack.MISSING, ExpertInputPack.MISSING, ExpertInputPack.MISSING)
                : wire.signalDistribution();
        AnalysisReport.Dashboard dash = wire.dashboard() == null
                ? new AnalysisReport.Dashboard(ExpertInputPack.MISSING, ExpertInputPack.MISSING,
                        ExpertInputPack.MISSING, ExpertInputPack.MISSING)
                : wire.dashboard();
        return new AnalysisReport(
                run.tradeDate() == null ? ExpertInputPack.MISSING : run.tradeDate(),
                run.period() == null ? ExpertInputPack.MISSING : run.period(),
                wire.summary() == null || wire.summary().isBlank() ? ExpertInputPack.MISSING : ThinkStripper.strip(wire.summary()),
                dist,
                new AnalysisReport.Dashboard(
                        stripOrMissing(dash.intelligence()),
                        stripOrMissing(dash.coreConclusion()),
                        stripOrMissing(dash.battlePlan()),
                        stripOrMissing(dash.dataPerspective())),
                List.copyOf(attached));
    }

    private static String stripOrMissing(String text) {
        return text == null || text.isBlank() ? ExpertInputPack.MISSING : ThinkStripper.strip(text);
    }

    // ---------------------------------------------------------------------
    // decision 汇总生产面（独立 ReActAgent + AnalysisReport schema 串行预热缓存）
    // ---------------------------------------------------------------------

    private static DecisionCall productionDecision(Model model) {
        if (model == null) {
            return segment -> Mono.error(new BizException(ExpertAnalyst.AI_NOT_CONFIGURED,
                    "LLM 未配置：请设置环境变量 AI_API_KEY（及可选 AI_BASE_URL / AI_MODEL_NAME）后重启。"));
        }
        ReActAgent agent = ReActAgent.builder()
                .name("decision")
                .sysPrompt(ExpertPromptAssets.DECISION_SYSPROMPT)
                .model(model)
                .maxIters(DECISION_MAX_ITERS)
                .build();
        return segment -> agent.call(List.of(new UserMessage(segment == null ? "" : segment)), warmDecisionSchema(), RuntimeContext.empty())
                .timeout(DECISION_TIMEOUT)
                .map(AnalysisOrchestrateExe::toWireReport)
                // M136：结构化输出形状在部分提供方上不稳定（同一天实测三种漂移形态：
                // dashboard 拍平/段值嵌套/整包缺席）。形状失败重订阅一次 decision 调用
                // ——只重跑汇总这一步，不重跑四专家 fan-out（那次重试代价是全编排的 5 倍）。
                // 超时/AI-101 不在此列：前者可能系统性慢（重试双倍时延），后者必须 fail-closed。
                .retryWhen(reactor.util.retry.Retry.max(1)
                        .filter(AnalysisOrchestrateExe::isDecisionShapeFailure));
        // 错误归一（AI-102 + safe 回显）统一在 execute 的编排边界处理，见上
    }

    /** 形状失败判定：toWireReport 的两类 AI-102（结构化输出缺失 / 绑定失败）。 */
    private static boolean isDecisionShapeFailure(Throwable t) {
        return t instanceof BizException biz && AI_ORCHESTRATE_FAILED.equals(biz.getErrCode());
    }

    /** 结构化绑定：hasStructuredData 判定 + getStructuredData（缺失/绑定失败 → AI-102 fail-closed）。 */
    private static AnalysisReport toWireReport(Msg reply) {
        if (reply == null || !reply.hasStructuredData()) {
            throw new BizException(AI_ORCHESTRATE_FAILED, "决策汇总结构化输出缺失");
        }
        try {
            return reply.getStructuredData(AnalysisReport.class);
        } catch (RuntimeException flat) {
            // M136：部分 OpenAI 兼容提供方会把 dashboard 四段**拍平到顶层**——
            // magpie/trae-cn deepseek-v4.1-flash-max 实测：intelligence / core_conclusion /
            // battle_plan / data_perspective 直接出现在顶层、无 dashboard 包裹层，Jackson
            // 报 Missing required creator property 'dashboard'（四专家单层 record 均正常，
            // 仅这一层嵌套被拍平）。归一化后经 agentscope 同一 JsonCodec 重绑一次；
            // 不是拍平形态（归一化无效）则透传原异常保留诊断，仍失败才 AI-102 fail-closed。
            Map<String, Object> raw = reply.getStructuredData(true);
            Map<String, Object> normalized = normalizeFlattenedDashboard(raw);
            if (normalized == raw) {
                throw flat;
            }
            try {
                return JsonUtils.getJsonCodec().convertValue(normalized, AnalysisReport.class);
            } catch (RuntimeException ex) {
                throw new BizException(AI_ORCHESTRATE_FAILED, "决策汇总绑定失败: " + SafeEcho.sanitize(String.valueOf(ex.getMessage())));
            }
        }
    }

    /** Dashboard 四段的线键 ↔ camelCase 别名（线键见 AnalysisReport.Dashboard 的 @JsonProperty）。 */
    private static final String[][] DASHBOARD_KEY_ALIASES = {
            {"intelligence", "intelligence"},
            {"core_conclusion", "coreConclusion"},
            {"battle_plan", "battlePlan"},
            {"data_perspective", "dataPerspective"},
    };

    /**
     * 拍平归一化（M136）：dashboard 缺失但四段键落在顶层时回卷为嵌套对象。
     *
     * <p>两层提供方漂移一并收口（magpie/trae-cn deepseek-v4.1-flash-max 实测）：
     * ① 四段键无 dashboard 包裹层；② 段值是 DSA 原生嵌套对象/数组而非字符串
     * （intelligence={summary,highlights,riskAlerts}、battle_plan={keyLevels,entry,…}）。
     * 嵌套值经 JSON 序列化为字符串段——信息原样保留、不造数；camelCase 别名收口到线键。
     * 已含 dashboard 或四段键全不在顶层 → 原样返回（调用方以引用相等判定「归一化无效」）。
     */
    static Map<String, Object> normalizeFlattenedDashboard(Map<String, Object> raw) {
        if (raw == null || raw.containsKey("dashboard")) {
            return raw;
        }
        Map<String, Object> dashboard = new LinkedHashMap<>();
        for (String[] alias : DASHBOARD_KEY_ALIASES) {
            Object wireKey = raw.get(alias[0]);
            Object camelKey = raw.get(alias[1]);
            Object v = wireKey != null ? wireKey : camelKey;
            if (v != null) {
                dashboard.put(alias[0], stringifySegment(v));
            }
        }
        if (dashboard.isEmpty()) {
            return raw;
        }
        Map<String, Object> normalized = new LinkedHashMap<>(raw);
        for (String[] alias : DASHBOARD_KEY_ALIASES) {
            normalized.remove(alias[0]);
            normalized.remove(alias[1]);
        }
        normalized.put("dashboard", dashboard);
        return normalized;
    }

    /** 段值字符串直通；DSA 原生嵌套形态（Map/List）JSON 序列化保真为字符串段。 */
    private static Object stringifySegment(Object v) {
        if (v == null || v instanceof CharSequence) {
            return v;
        }
        try {
            return JSON.writeValueAsString(v);
        } catch (Exception e) {
            return String.valueOf(v);
        }
    }

    /** 汇总失败归一：BizException 原样透传（AI-101/AI-102 语义保留），其余包 AI-102 + safe() 回显。 */
    private static Mono<AnalysisReport> toOrchestrateFailure(Throwable e) {
        if (e instanceof BizException biz) {
            return Mono.error(biz);
        }
        return Mono.error(new BizException(AI_ORCHESTRATE_FAILED,
                "决策汇总失败: " + SafeEcho.sanitize(String.valueOf(e.getMessage()))));
    }

    /** decision schema 串行预热（与 ExpertAnalyst 同方案：全应用唯一一次经过共享生成器）。 */
    static JsonNode warmDecisionSchema() {
        JsonNode node = decisionSchema;
        if (node != null) {
            return node;
        }
        synchronized (SCHEMA_LOCK) {
            if (decisionSchema == null) {
                decisionSchema = JSON.valueToTree(JsonSchemaUtils.generateSchemaFromClass(AnalysisReport.class));
            }
            return decisionSchema;
        }
    }

    // ---------------------------------------------------------------------
    // 分歧显式化（DSA src/agent/disagreement.py 移植：方向分桶 + conflict_type + hint）
    // ---------------------------------------------------------------------

    /** 专家方向关键词分桶与冲突分类（简单关键词判定，票 02 允许口径；纯函数可测）。 */
    static final class Disagreement {

        enum Direction { BULLISH, BEARISH, NEUTRAL }

        private static final List<String> BULLISH_KEYWORDS = List.of(
                "买入", "看多", "利好", "做多", "加仓", "增持", "上涨", "突破", "buy", "bullish");
        private static final List<String> BEARISH_KEYWORDS = List.of(
                "卖出", "看空", "利空", "做空", "减仓", "规避", "下跌", "破位", "sell", "bearish");

        private Disagreement() {
        }

        /** 单专家方向判定：降级/空白意见不参与方向（DSA invalid opinion 不进桶）。 */
        static Direction direction(ExpertOpinion opinion) {
            if (opinion == null || opinion.degraded) {
                return Direction.NEUTRAL;
            }
            String text = ((opinion.title == null ? "" : opinion.title) + "|"
                    + (opinion.viewpoint == null ? "" : opinion.viewpoint)).toLowerCase(Locale.ROOT);
            boolean bull = BULLISH_KEYWORDS.stream().anyMatch(text::contains);
            boolean bear = BEARISH_KEYWORDS.stream().anyMatch(text::contains);
            if (bull && !bear) {
                return Direction.BULLISH;
            }
            if (bear && !bull) {
                return Direction.BEARISH;
            }
            return Direction.NEUTRAL;
        }

        /** 冲突类型（DSA _classify_conflict_type 移植：mixed/aligned/with_neutral/insufficient）。 */
        static String conflictType(List<ExpertOpinion> opinions) {
            // DSA invalid opinion 不进桶：降级意见既不算方向也不算中性，只进「未参与」
            List<ExpertOpinion> valid = opinions.stream().filter(o -> o != null && !o.degraded).toList();
            long bull = valid.stream().filter(o -> direction(o) == Direction.BULLISH).count();
            long bear = valid.stream().filter(o -> direction(o) == Direction.BEARISH).count();
            boolean hasNeutral = valid.stream().anyMatch(o -> direction(o) == Direction.NEUTRAL);
            if (bull > 0 && bear > 0) {
                return "mixed_directional_signals";
            }
            if (bull > 0) {
                return hasNeutral ? "bullish_with_neutral" : "aligned_bullish";
            }
            if (bear > 0) {
                return hasNeutral ? "bearish_with_neutral" : "aligned_bearish";
            }
            return hasNeutral ? "aligned_neutral" : "insufficient_opinions";
        }

        /** 分歧摘要段（拼入 decision 汇总段；方向性分歧时强制「分歧点」显式化）。 */
        static String summarize(List<ExpertOpinion> opinions) {
            StringBuilder sb = new StringBuilder("## 专家分歧摘要（DSA disagreement.py 语义移植）\n");
            sb.append("- 方向判定：");
            for (ExpertOpinion op : opinions) {
                String id = op == null || op.expertId == null || op.expertId.isBlank() ? "unknown" : op.expertId;
                String dir;
                if (op != null && op.degraded) {
                    dir = "未参与（视角降级）";
                } else {
                    dir = switch (direction(op)) {
                        case BULLISH -> "看多";
                        case BEARISH -> "看空";
                        case NEUTRAL -> "中性";
                    };
                }
                sb.append(id).append('=').append(dir).append("；");
            }
            sb.append('\n');
            String type = conflictType(opinions);
            sb.append("- 冲突类型：").append(type).append('\n');
            if ("mixed_directional_signals".equals(type)) {
                sb.append("- 汇总要求：存在方向性分歧，summary 必须显式列出「分歧点」")
                        .append("（哪些专家看多、哪些看空、分歧焦点），并说明取舍依据。\n");
            }
            return sb.toString();
        }
    }
}
