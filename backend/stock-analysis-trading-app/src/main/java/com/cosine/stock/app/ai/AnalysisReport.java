package com.cosine.stock.app.ai;

import com.cosine.stock.app.ai.expert.ExpertOpinion;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import java.util.List;

/**
 * 每日 AI 日报结构化产物（票 M5-02 ③ fan-in）：decision 汇总专家的 structured output。
 *
 * <p>形态为 record（AgentScope 结构化输出走同一条 Jackson/victools 反射路径，research 结论 2）；
 * dashboard 四段是 DSA {@code src/schemas/report_schema.py} Dashboard 结构的移植——
 * 线格式键名保留 DSA 原名（{@code intelligence / core_conclusion / battle_plan / data_perspective}，
 * 经 {@code @JsonProperty} 显式命名），Java 侧为 camelCase 组件。四段在本仓简化为字符串
 * （DSA 的嵌套对象由 decision prompt 约束其内容语义，见 {@code ExpertPromptAssets.DECISION_SYSPROMPT}）。
 *
 * <p>{@link #experts} 为 Java 侧回填的编排产物（fan-out 四份 {@link ExpertOpinion} 原样挂载）：
 * {@code @JsonIgnore} 不进 schema、不由模型填写（同票 01 {@code ExpertOpinion.raw} 的兜底字段形态），
 * 避免模型复述意见引入幻觉。schema 生成走 {@code AnalysisOrchestrateExe} 的串行预热缓存
 * （2.0.2 共享 SchemaGenerator 并发隐患规避，同票 01 方案）。
 *
 * <p>时段取值三档（spec Q3）：{@link #PERIOD_PREMARKET} / {@link #PERIOD_MIDDAY} / {@link #PERIOD_POSTMARKET}。
 */
public record AnalysisReport(
        @JsonProperty(required = true)
        @JsonPropertyDescription("交易日，原样回填用户消息给出的值，格式 YYYY-MM-DD")
        String tradeDate,

        @JsonProperty(required = true)
        @JsonPropertyDescription("报告时段，原样回填用户消息给出的值，只能取：盘前/午盘/盘后")
        String period,

        @JsonProperty(required = true)
        @JsonPropertyDescription("综合总结，150 字以内；专家存在方向性分歧时必须显式列出「分歧点」（谁看多、谁看空、分歧焦点）与取舍依据")
        String summary,

        @JsonProperty(required = true)
        @JsonPropertyDescription("四份专家意见的方向分布统计")
        SignalDistribution signalDistribution,

        @JsonProperty(required = true)
        @JsonPropertyDescription("决策仪表盘，四段结构（DSA dashboard 移植）")
        Dashboard dashboard,

        /** fan-out 意见挂载（Java 侧回填，不进 schema、不由模型填写）。 */
        @JsonIgnore
        List<ExpertOpinion> experts) {

    /** 报告时段三档（spec Q3：盘前/午盘/盘后）。 */
    public static final String PERIOD_PREMARKET = "盘前";
    public static final String PERIOD_MIDDAY = "午盘";
    public static final String PERIOD_POSTMARKET = "盘后";

    /** 方向分布三桶（buy/watch/sell）：decision 按四份意见如实统计。 */
    public record SignalDistribution(
            @JsonProperty(required = true)
            @JsonPropertyDescription("看多阵营：逗号分隔的专家 id（如 technical,specialist），无则填「无」")
            String buy,

            @JsonProperty(required = true)
            @JsonPropertyDescription("观望阵营：逗号分隔的专家 id，无则填「无」")
            String watch,

            @JsonProperty(required = true)
            @JsonPropertyDescription("看空阵营：逗号分隔的专家 id，无则填「无」")
            String sell) {
    }

    /**
     * 决策仪表盘四段（DSA Dashboard 结构移植；线格式键名保留 DSA 原名，值为字符串段）：
     * intelligence=情报面汇总；core_conclusion=核心结论（首句≤30字）；
     * battle_plan=作战计划（关键价位/进场/止损/仓位/观察清单）；data_perspective=数据视角
     * （趋势/价位/量能解读，只引用专家引用过的数据）。
     */
    public record Dashboard(
            @JsonProperty(value = "intelligence", required = true)
            @JsonPropertyDescription("情报面汇总：新闻/舆情要点与风险提示，降级专家视角如实标注缺失")
            String intelligence,

            @JsonProperty(value = "core_conclusion", required = true)
            @JsonPropertyDescription("核心结论：一句话方向（首句≤30字）+ 仓位建议；high 级风险存在时方向相应下调")
            String coreConclusion,

            @JsonProperty(value = "battle_plan", required = true)
            @JsonPropertyDescription("作战计划：关键价位/进场/止损止盈/仓位与观察清单；只使用专家意见中出现过的价位，缺失处写「（缺失）」")
            String battlePlan,

            @JsonProperty(value = "data_perspective", required = true)
            @JsonPropertyDescription("数据视角：趋势/价位/量能的数据面解读，只引用专家引用过的数据，不编造")
            String dataPerspective) {
    }
}
