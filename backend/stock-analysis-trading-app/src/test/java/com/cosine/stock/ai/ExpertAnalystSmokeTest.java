package com.cosine.stock.ai;

import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.ai.expert.ExpertAnalyst;
import com.cosine.stock.app.ai.expert.ExpertOpinion;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M5-01 真实 LLM 冒烟：单专家全链「组 prompt → call(schema 预热) → 结构化 → think 剥离」。
 * AI_API_KEY 不存在的环境自动跳过（CI 无 key）；存在时真实调用一次（SiliconFlow
 * DeepSeek，注意额度——本测试仅一次 LLM 往返）。
 * LLM 提供方不可用（余额不足/限流等，expert 走降级兜底）时按 assumption 中止（skip），
 * 不假绿也不打红 reactor；充值后重跑即恢复真实断言。
 * 密钥零进入：断言与输出均不打印/不比对 key 原值（仅断言意见回显不含 key）。
 */
@EnabledIfEnvironmentVariable(named = "AI_API_KEY", matches = ".+")
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class ExpertAnalystSmokeTest {

    private static final String TECHNICAL_SYS_PROMPT = """
            你是量化交易工作台的技术面专家（technical）。只依据用户给出的数据做判断，
            不得编造未提供的数据。按 ExpertOpinion 结构输出：
            title/viewpoint/confidence(low|medium|high)/dataCoverage(0..1)/risks[]。
            viewpoint 直接给结论与依据，不要输出思考过程。
            """;

    @Test
    void technicalExpertReturnsStructuredOpinionWithoutThinkResidue() {
        String apiKey = System.getenv("AI_API_KEY");
        String baseUrl = System.getenv("AI_BASE_URL");
        String modelName = System.getenv("AI_MODEL_NAME");
        assertThat(apiKey).isNotBlank();

        Model model = new ModelFactory().expertModel(apiKey, baseUrl, modelName);
        ExpertAnalyst expert = new ExpertAnalyst(model, "technical", TECHNICAL_SYS_PROMPT);
        expert.warmUpSchema();   // 启动期口径：真实调用前串行预热 schema（2.0.2 并发隐患规避）

        String userData = """
                动量截面数据（近 20 个交易日，数据覆盖率 100%）：
                - 600519 贵州茅台：区间涨幅 +2.1%，量能持平
                - 300750 宁德时代：区间涨幅 +8.7%，量能放大至 1.8 倍
                - 300308 中际旭创：区间涨幅 -5.3%，量能萎缩至 0.7 倍
                请对以上三只股票给出技术面观点。
                """;

        ExpertOpinion opinion = expert.analyze(userData);

        // 提供方不可用（降级兜底）→ assumption 中止（skip），不打假绿也不让 reactor 变红
        if (opinion.degraded) {
            System.out.println("[M5-01 冒烟] 降级路径触发（LLM 未返回有效意见）: " + opinion.viewpoint);
        }
        Assumptions.assumeTrue(!opinion.degraded,
                "LLM 提供方不可用（账户余额/限流等），冒烟跳过——充值后重跑验证结构化全链");

        // 结构化绑定断言：非空 + 枚举合法 + 覆盖率归一区间
        assertThat(opinion).isNotNull();
        assertThat(opinion.expertId).isEqualTo("technical");
        assertThat(opinion.confidenceValue())
                .isIn(ExpertOpinion.Confidence.LOW, ExpertOpinion.Confidence.MEDIUM, ExpertOpinion.Confidence.HIGH);
        assertThat(opinion.coverage()).isBetween(0.0, 1.0);
        assertThat(opinion.viewpoint).isNotBlank();

        // think 零残留（spec Q5）：标题/正文/raw 三处出口均不得含 think 标记
        String combined = opinion.title + "|" + opinion.viewpoint + "|" + (opinion.raw == null ? "" : opinion.raw);
        assertThat(combined).doesNotContain("<think>").doesNotContain("</think>");

        // 密钥零进入：意见回显不得携带 key 原值
        assertThat(combined).doesNotContain(apiKey);

        // 冒烟留证（内容均为剥离后产物，无 think、无密钥）
        System.out.println("[M5-01 冒烟] expertId=" + opinion.expertId
                + " confidence=" + opinion.confidenceValue()
                + " dataCoverage=" + opinion.coverage());
        System.out.println("[M5-01 冒烟] title=" + opinion.title);
        System.out.println("[M5-01 冒烟] viewpoint=" + opinion.viewpoint);
        System.out.println("[M5-01 冒烟] risks=" + opinion.risks);
    }
}
