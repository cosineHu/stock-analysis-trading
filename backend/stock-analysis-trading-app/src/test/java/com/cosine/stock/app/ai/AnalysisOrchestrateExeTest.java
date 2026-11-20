package com.cosine.stock.app.ai;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.AnalysisOrchestrateExe.AnalysisRun;
import com.cosine.stock.app.ai.expert.ExpertAnalyst;
import com.cosine.stock.app.ai.expert.ExpertOpinion;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票 M5-02 单测（全部 stub 函数面，零真实 LLM）：① zip 降级路径（单专家异常隔离）；
 * ② fan-out 超时预算（DSA 切片语义）；③ AI-101 fail-closed；④ decision 失败 fail-closed
 * + safe() 回显；⑤ 汇总段与分歧显式化；⑥ AnalysisReport schema（dashboard 四段/experts 不进
 * schema）。AgentScope Agent 不可 mock——编排面经 {@code ExpertCall}/{@code DecisionCall}
 * 函数式接口注入 stub（设计时保证可测）。
 */
class AnalysisOrchestrateExeTest {

    private static final Duration SMALL_BUDGET = Duration.ofMillis(200);

    // ---------------------------------------------------------------- fixtures

    private static ExpertOpinion opinion(String id, String viewpoint, boolean degraded) {
        ExpertOpinion op = new ExpertOpinion();
        op.expertId = id;
        op.title = id + " 标题";
        op.viewpoint = viewpoint;
        op.confidence = "high";
        op.dataCoverage = 0.9;
        op.risks = List.of(id + " 风险");
        op.degraded = degraded;
        return op;
    }

    private static Map<String, String> segments() {
        return Map.of(
                AnalysisOrchestrateExe.EXPERT_TECHNICAL, "技术面数据段",
                AnalysisOrchestrateExe.EXPERT_INTEL, "情报段",
                AnalysisOrchestrateExe.EXPERT_RISK, "风险段",
                AnalysisOrchestrateExe.EXPERT_SPECIALIST, "策略段");
    }

    private static AnalysisRun run(Map<String, String> segments) {
        return new AnalysisRun("600519", "贵州茅台", "2026-09-10", AnalysisReport.PERIOD_POSTMARKET, segments);
    }

    private static AnalysisReport wire() {
        return new AnalysisReport("model-echo-date", "model-echo-period", "综合总结文本",
                new AnalysisReport.SignalDistribution("technical", "intel", "risk"),
                new AnalysisReport.Dashboard("情报面汇总", "核心结论：中性偏多", "作战计划", "数据视角"),
                null);
    }

    private static AnalysisOrchestrateExe exe(Map<String, AnalysisOrchestrateExe.ExpertCall> experts,
                                              AnalysisOrchestrateExe.DecisionCall decision,
                                              Duration budget) {
        return new AnalysisOrchestrateExe(experts, decision, budget);
    }

    // ---------------------------------------------------------------- ① zip 降级

    @Test
    void singleExpertFailureDegradesThatViewpointOnlyAndZipStillCompletes() {
        AtomicReference<String> synthesis = new AtomicReference<>();
        AnalysisOrchestrateExe orchestrator = exe(Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_TECHNICAL, "突破压力位，建议买入", false)),
                        AnalysisOrchestrateExe.EXPERT_INTEL, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_INTEL, "舆情利好，催化明确", false)),
                        // 单专家异常：zip fail-fast 规避面——该视角降级，其余照常
                        AnalysisOrchestrateExe.EXPERT_RISK, seg -> Mono.error(new RuntimeException("provider 503 boom")),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_SPECIALIST, "无策略触发", false))),
                segment -> {
                    synthesis.set(segment);
                    return Mono.just(wire());
                },
                Duration.ofSeconds(30));

        AnalysisReport report = orchestrator.execute(run(segments())).block(Duration.ofSeconds(5));

        assertThat(report).isNotNull();
        // 四份意见齐挂载，规范序不乱
        assertThat(report.experts()).hasSize(4);
        assertThat(report.experts()).extracting(o -> o.expertId)
                .containsExactly("technical", "intel", "risk", "specialist");
        // 异常专家降级：该视角分析缺失 + low + degraded
        ExpertOpinion risk = report.experts().get(2);
        assertThat(risk.degraded).isTrue();
        assertThat(risk.viewpoint).isEqualTo(AnalysisOrchestrateExe.MISSING_VIEWPOINT);
        assertThat(risk.confidenceValue()).isEqualTo(ExpertOpinion.Confidence.LOW);
        assertThat(risk.coverage()).isEqualTo(0.0);
        // 其余专家照常
        assertThat(report.experts().get(0).degraded).isFalse();
        assertThat(report.experts().get(1).degraded).isFalse();
        assertThat(report.experts().get(3).degraded).isFalse();
        // 汇总段拿到三份正常观点 + 降级披露
        assertThat(synthesis.get()).contains("突破压力位，建议买入").contains("[降级]");
        // 报告权威字段覆写模型回显 + dashboard 四段落定
        assertThat(report.tradeDate()).isEqualTo("2026-09-10");
        assertThat(report.period()).isEqualTo(AnalysisReport.PERIOD_POSTMARKET);
        assertThat(report.summary()).isEqualTo("综合总结文本");
        assertThat(report.dashboard().intelligence()).isEqualTo("情报面汇总");
    }

    @Test
    void stubExpertIdBlankIsBackfilledByOrchestration() {
        AnalysisOrchestrateExe orchestrator = exe(Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL, seg -> {
                            ExpertOpinion blank = opinion("", "观点", false);
                            return Mono.just(blank);
                        },
                        AnalysisOrchestrateExe.EXPERT_INTEL, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_INTEL, "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_RISK, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_RISK, "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_SPECIALIST, "观点", false))),
                segment -> Mono.just(wire()),
                Duration.ofSeconds(30));

        AnalysisReport report = orchestrator.execute(run(segments())).block(Duration.ofSeconds(5));
        assertThat(report).isNotNull();
        assertThat(report.experts().get(0).expertId).isEqualTo("technical");   // 身份归编排所有
    }

    @Test
    void emptyExpertMonoDegradesInsteadOfSilentlyEmptyingZip() {
        // Mono.zip 任一路 complete-empty 会让整体变 empty——防护面：空返回按降级处理
        AnalysisOrchestrateExe orchestrator = exe(Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_TECHNICAL, "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_INTEL, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_INTEL, "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_RISK, seg -> Mono.empty(),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_SPECIALIST, "观点", false))),
                segment -> Mono.just(wire()),
                Duration.ofSeconds(30));

        AnalysisReport report = orchestrator.execute(run(segments())).block(Duration.ofSeconds(5));
        assertThat(report).isNotNull();
        assertThat(report.experts().get(2).degraded).isTrue();
        assertThat(report.experts().get(2).viewpoint).isEqualTo(AnalysisOrchestrateExe.MISSING_VIEWPOINT);
    }

    // ---------------------------------------------------------------- ② 超时预算

    @Test
    void hangingExpertHitsFanOutBudgetSliceAndDegrades() {
        // DSA AgentSkillScheduler 预算切片：整批预算/专家数 = 单专家超时（200ms/4 = 50ms）
        AnalysisOrchestrateExe orchestrator = exe(Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_TECHNICAL, "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_INTEL, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_INTEL, "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_RISK, seg -> Mono.never(),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_SPECIALIST, "观点", false))),
                segment -> Mono.just(wire()),
                SMALL_BUDGET);

        AnalysisReport report = orchestrator.execute(run(segments())).block(Duration.ofSeconds(5));

        assertThat(report).isNotNull();   // 挂起专家被切片超时收割，整批不悬挂（block 5s 兜底）
        ExpertOpinion risk = report.experts().get(2);
        assertThat(risk.degraded).isTrue();
        assertThat(risk.viewpoint).isEqualTo(AnalysisOrchestrateExe.MISSING_VIEWPOINT);
        assertThat(risk.confidenceValue()).isEqualTo(ExpertOpinion.Confidence.LOW);
        assertThat(report.experts().get(0).degraded).isFalse();
        assertThat(report.experts().get(3).degraded).isFalse();
    }

    // ---------------------------------------------------------------- ③ AI-101 fail-closed

    @Test
    void llmNotConfiguredFailsClosedInsteadOfFourFakeOpinions() {
        AnalysisOrchestrateExe orchestrator = exe(Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL, seg -> Mono.error(new BizException(ExpertAnalyst.AI_NOT_CONFIGURED, "LLM 未配置")),
                        AnalysisOrchestrateExe.EXPERT_INTEL, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_INTEL, "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_RISK, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_RISK, "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST, seg -> Mono.just(opinion(AnalysisOrchestrateExe.EXPERT_SPECIALIST, "观点", false))),
                segment -> Mono.just(wire()),
                Duration.ofSeconds(30));

        assertThatThrownBy(() -> orchestrator.execute(run(segments())).block(Duration.ofSeconds(5)))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(ExpertAnalyst.AI_NOT_CONFIGURED));
    }

    /**
     * [M31 修] Spring 装配面：AI 三变量未配置时即便容器里有（空 key）Model bean，
     * 也必须立刻 AI-101 fail-closed，而不是真发 HTTP 等 connect timeout
     * （盘后管道回调在 rerun 请求线程同步调用 → 一次 rerun 被拖 270s 的根因）。
     * 桩 Model 的 stream 恒抛——真被调用即测试失败。
     */
    @Test
    void unconfiguredEnvFailsClosedEvenWhenModelBeanPresent() {
        io.agentscope.core.model.Model stubModel = new io.agentscope.core.model.Model() {
            @Override
            public reactor.core.publisher.Flux<io.agentscope.core.model.ChatResponse> stream(
                    List<io.agentscope.core.message.Msg> messages,
                    List<io.agentscope.core.model.ToolSchema> tools,
                    io.agentscope.core.model.GenerateOptions options) {
                return reactor.core.publisher.Flux.error(
                        new AssertionError("AI 未配置时不应发起任何模型调用"));
            }

            @Override
            public String getModelName() {
                return "stub-empty-key-model";
            }
        };
        org.springframework.beans.factory.ObjectProvider<io.agentscope.core.model.Model> provider =
                new org.springframework.beans.factory.ObjectProvider<>() {
                    @Override
                    public io.agentscope.core.model.Model getObject() {
                        return stubModel;
                    }
                };
        // 三变量全空 = env 未配置（Model bean 却在容器里——agentscope starter 空 key 实例）
        AnalysisOrchestrateExe orchestrator = new AnalysisOrchestrateExe(provider, "", "", "");
        assertThatThrownBy(() -> orchestrator.execute(run(segments())).block(Duration.ofSeconds(5)))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(ExpertAnalyst.AI_NOT_CONFIGURED));
    }

    @Test
    void missingSegmentFailsClosedWithExplicitId() {
        AnalysisOrchestrateExe orchestrator = exe(Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL, seg -> Mono.just(opinion("technical", "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_INTEL, seg -> Mono.just(opinion("intel", "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_RISK, seg -> Mono.just(opinion("risk", "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST, seg -> Mono.just(opinion("specialist", "观点", false))),
                segment -> Mono.just(wire()),
                Duration.ofSeconds(30));

        Map<String, String> gappy = Map.of(
                AnalysisOrchestrateExe.EXPERT_TECHNICAL, "技术面数据段",
                AnalysisOrchestrateExe.EXPERT_INTEL, "情报段",
                AnalysisOrchestrateExe.EXPERT_SPECIALIST, "策略段");   // 缺 risk 段

        assertThatThrownBy(() -> orchestrator.execute(run(gappy)).block(Duration.ofSeconds(5)))
                .isInstanceOfSatisfying(BizException.class, e -> {
                    assertThat(e.getErrCode()).isEqualTo(AnalysisOrchestrateExe.AI_ORCHESTRATE_FAILED);
                    assertThat(e.getMessage()).contains(AnalysisOrchestrateExe.EXPERT_RISK);
                });
    }

    // ---------------------------------------------------------------- ④ decision 失败 fail-closed

    @Test
    void decisionFailureIsFailClosedWithSafeErrorEcho() {
        AnalysisOrchestrateExe orchestrator = exe(Map.of(
                        AnalysisOrchestrateExe.EXPERT_TECHNICAL, seg -> Mono.just(opinion("technical", "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_INTEL, seg -> Mono.just(opinion("intel", "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_RISK, seg -> Mono.just(opinion("risk", "观点", false)),
                        AnalysisOrchestrateExe.EXPERT_SPECIALIST, seg -> Mono.just(opinion("specialist", "观点", false))),
                segment -> Mono.error(new RuntimeException("upstream 503! @#$ 秘密-key=abc123")),
                Duration.ofSeconds(30));

        assertThatThrownBy(() -> orchestrator.execute(run(segments())).block(Duration.ofSeconds(5)))
                .isInstanceOfSatisfying(BizException.class, e -> {
                    assertThat(e.getErrCode()).isEqualTo(AnalysisOrchestrateExe.AI_ORCHESTRATE_FAILED);
                    // MiningRunExe.safe 风格：仅受限字符 + 截断，不回显堆栈/密钥/特殊字符
                    assertThat(e.getMessage()).contains("upstream503");
                    assertThat(e.getMessage()).doesNotContain("!").doesNotContain("@").doesNotContain("=");
                });
    }

    // ---------------------------------------------------------------- ⑤ 汇总段 + 分歧显式化

    @Test
    void synthesisSegmentCarriesOpinionsAndForcesDisagreementDisclosure() {
        List<ExpertOpinion> mixed = List.of(
                opinion("technical", "均线多头排列，建议买入", false),
                opinion("intel", "消息面中性", false),
                opinion("risk", "破位下行风险，建议规避卖出", false),
                opinion("specialist", "无策略触发信号", false));

        String segment = AnalysisOrchestrateExe.buildSynthesisSegment(run(segments()), mixed);

        assertThat(segment).contains("### technical").contains("均线多头排列，建议买入");
        assertThat(segment).contains("### risk").contains("破位下行风险，建议规避卖出");
        assertThat(segment).contains("2026-09-10").contains(AnalysisReport.PERIOD_POSTMARKET);
        // DSA disagreement.py 移植：方向分桶 + conflict_type + 强制「分歧点」显式化
        assertThat(segment).contains("mixed_directional_signals").contains("分歧点");
    }

    @Test
    void conflictTypeClassificationMatchesDsaTaxonomy() {
        List<ExpertOpinion> alignedBullish = List.of(
                opinion("technical", "买入信号明确", false),
                opinion("intel", "利好催化，看多", false),
                opinion("risk", "当日无触发", false),
                opinion("specialist", "策略信号中性", false));
        assertThat(AnalysisOrchestrateExe.Disagreement.conflictType(alignedBullish)).isEqualTo("bullish_with_neutral");

        List<ExpertOpinion> alignedBearish = List.of(
                opinion("technical", "破位下跌", false),
                opinion("intel", "利空事件", false),
                opinion("risk", "风险规避", false),
                opinion("specialist", "策略信号提示离场看空", false));
        assertThat(AnalysisOrchestrateExe.Disagreement.conflictType(alignedBearish)).isEqualTo("aligned_bearish");

        List<ExpertOpinion> degradedOnly = List.of(
                opinion("technical", "任意", true),
                opinion("intel", "任意", true),
                opinion("risk", "任意", true),
                opinion("specialist", "任意", true));
        assertThat(AnalysisOrchestrateExe.Disagreement.conflictType(degradedOnly)).isEqualTo("insufficient_opinions");

        // 降级意见不参与方向（DSA invalid opinion 不进桶）：两看多 + 一中性 + 一降级
        List<ExpertOpinion> partial = List.of(
                opinion("technical", "买入", false),
                opinion("intel", "看多", false),
                opinion("risk", "中性观察", false),
                opinion("specialist", "任意", true));
        assertThat(AnalysisOrchestrateExe.Disagreement.conflictType(partial)).isEqualTo("bullish_with_neutral");
        assertThat(AnalysisOrchestrateExe.Disagreement.summarize(partial)).contains("未参与（视角降级）");
    }

    // ---------------------------------------------------------------- ⑥ AnalysisReport schema

    @Test
    void decisionSchemaCoversDashboardFourSegmentsButOmitsExperts() {
        JsonNode schema = AnalysisOrchestrateExe.warmDecisionSchema();

        JsonNode properties = schema.get("properties");
        assertThat(properties).isNotNull();
        for (String field : new String[]{"tradeDate", "period", "summary", "signalDistribution", "dashboard"}) {
            assertThat(properties.has(field)).as("schema 应含字段 %s", field).isTrue();
        }
        // experts 为 Java 侧挂载：不进 schema、不由模型填写（防复述幻觉）
        assertThat(properties.has("experts")).isFalse();

        // dashboard 四段 = DSA 线格式键名（report_schema.py 移植）
        JsonNode dashboardProps = properties.at("/dashboard/properties");
        assertThat(dashboardProps.has("intelligence")).isTrue();
        assertThat(dashboardProps.has("core_conclusion")).isTrue();
        assertThat(dashboardProps.has("battle_plan")).isTrue();
        assertThat(dashboardProps.has("data_perspective")).isTrue();

        // signalDistribution 三桶
        JsonNode distProps = properties.at("/signalDistribution/properties");
        assertThat(distProps.has("buy")).isTrue();
        assertThat(distProps.has("watch")).isTrue();
        assertThat(distProps.has("sell")).isTrue();
    }

    @Test
    void decisionSchemaWarmupIsIdempotent() {
        assertThat(AnalysisOrchestrateExe.warmDecisionSchema())
                .isSameAs(AnalysisOrchestrateExe.warmDecisionSchema());
    }
}
