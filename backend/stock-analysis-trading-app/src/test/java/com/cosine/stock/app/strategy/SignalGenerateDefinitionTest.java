package com.cosine.stock.app.strategy;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.domain.signal.SignalAiDefinition;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;

import java.util.List;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 声明式定义生成全链（checkpoint §二十三）：<b>实测修复回归</b>——LLM 文本须经
 * 三级容错提取再进白名单校验（原实现直传文本给 {@code parseAndValidate}，
 * 真实调用恒「AI 返回的 JSON 不是对象」400）。Model 桩返回围栏 JSON 文本，
 * 走真实 streamLlm → extractJsonObject → parseAndValidate 全链。
 */
class SignalGenerateDefinitionTest {

    /** 单响应 Model 桩：固定文本 + 空工具面（声明式生成不注册工具）。 */
    private static Model fakeModel(String text) {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools,
                                             GenerateOptions options) {
                return Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text(text).build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "fake";
            }
        };
    }

    @Test
    void generateDefinitionParsesModelJsonThroughTolerantExtractor() {
        String fenced = "以下是信号定义：\n```json\n"
                + "{\"name\":\"放量上涨\",\"conditions\":["
                + "{\"left\":\"change_pct\",\"op\":\">\",\"right\":\"3\","
                + "\"leftDays\":0,\"rightDays\":0}]}\n```";
        SignalGenerateExe exe = new SignalGenerateExe(fakeModel(fenced),
                new ModelFactory(), "k", "http://b", "m");
        SignalAiDefinition.Definition definition =
                exe.generateDefinition("涨跌幅大于3%的信号", "long", null);
        assertThat(definition.name()).isEqualTo("放量上涨");
        assertThat(definition.conditions()).hasSize(1);
        assertThat(definition.conditions().get(0).left()).isEqualTo("change_pct");
    }

    @Test
    void unconfiguredModelFailsClosedBeforeHttpCall() {
        SignalGenerateExe exe = new SignalGenerateExe(fakeModel("unused"),
                new ModelFactory(), "", "", "");
        assertThatThrownBy(() -> exe.generateDefinition("x", "long", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("AI API Key 未配置");
    }

    @Test
    void blankDescriptionRejectedBeforeConfiguredGate() {
        SignalGenerateExe exe = new SignalGenerateExe(fakeModel("unused"),
                new ModelFactory(), "", "", "");
        assertThatThrownBy(() -> exe.generateDefinition("  ", "long", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请先描述信号思路");
    }

    @Test
    void diagnoseProducesSummaryAndValidatedDefinition() {
        // 契约：第一行变更说明 + 随后 JSON（提取器容忍前导散文）
        String text = "提高涨幅阈值并叠加量能确认\n"
                + "{\"name\":\"收紧\",\"conditions\":["
                + "{\"left\":\"change_pct\",\"op\":\">\",\"right\":\"5\","
                + "\"leftDays\":0,\"rightDays\":0}]}";
        SignalGenerateExe exe = new SignalGenerateExe(fakeModel(text),
                new ModelFactory(), "k", "http://b", "m");
        SignalGenerateExe.IterationProposal proposal = exe.diagnose("long",
                "策略描述：d",
                "{\"name\":\"原始\",\"conditions\":[{\"left\":\"change_pct\","
                        + "\"op\":\">\",\"right\":\"3\",\"leftDays\":0,\"rightDays\":0}]}",
                "total_return=0.05, win_rate=0.4");
        assertThat(proposal.changeSummary()).isEqualTo("提高涨幅阈值并叠加量能确认");
        assertThat(proposal.definition().name()).isEqualTo("收紧");
        assertThat(proposal.definition().conditions()).hasSize(1);
    }
}
