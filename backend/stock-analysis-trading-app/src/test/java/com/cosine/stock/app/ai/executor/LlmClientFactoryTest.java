package com.cosine.stock.app.ai.executor;

import com.cosine.stock.domain.setting.LlmPurpose;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票16 AC6：每请求工厂 —— 同一解析结果两次构建得到不同实例，
 * 无单例共享可变状态（ADR-0005）。
 */
class LlmClientFactoryTest {

    @Test
    void buildsFreshInstancePerRequest() {
        LlmClientFactory factory = new LlmClientFactory();
        LlmResolveQryExe.ResolvedLlm resolved = new LlmResolveQryExe.ResolvedLlm(
                7L, LlmPurpose.REPORT, "user_purpose", 101L, "openai_compatible",
                "http://127.0.0.1:9999/v1", "test-model", "sk-abc");

        OpenAIChatModel first = factory.create(resolved);
        OpenAIChatModel second = factory.create(resolved);

        assertThat(first).isNotSameAs(second);                 // 每请求全新实例
        assertThat(first).isNotEqualTo(second);
        assertThat(first.getModelName()).isEqualTo("test-model");
        assertThat(second.getModelName()).isEqualTo("test-model");
    }

    @Test
    void toleratesNullApiKeyForLocalEndpoints() {
        LlmClientFactory factory = new LlmClientFactory();
        LlmResolveQryExe.ResolvedLlm keyless = new LlmResolveQryExe.ResolvedLlm(
                7L, LlmPurpose.REPORT, "user_purpose", 102L, "ollama",
                "http://127.0.0.1:11434/v1", "llama3", null);

        OpenAIChatModel model = factory.create(keyless);
        assertThat(model).isNotNull();
        assertThat(model.getModelName()).isEqualTo("llama3");
    }
}
