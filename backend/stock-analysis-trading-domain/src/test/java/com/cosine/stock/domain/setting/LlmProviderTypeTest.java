package com.cosine.stock.domain.setting;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.LlmErrors;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票16 AC1：供应商枚举校验矩阵 —— 非法类型被拒；各类型必填字段 fail-closed；
 * 默认 base_url 回填；base_url 归一化。
 */
class LlmProviderTypeTest {

    @Test
    void fromAcceptsCodeCaseInsensitively() {
        assertThat(LlmProviderType.from("deepseek")).isEqualTo(LlmProviderType.DEEPSEEK);
        assertThat(LlmProviderType.from("DEEPSEEK")).isEqualTo(LlmProviderType.DEEPSEEK);
        assertThat(LlmProviderType.from(" OpenAI_Compatible ")).isEqualTo(LlmProviderType.OPENAI_COMPATIBLE);
    }

    @Test
    void fromRejectsUnknownBlankAndNull() {
        assertThatThrownBy(() -> LlmProviderType.from("nope"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(LlmErrors.PROVIDER_INVALID));
        assertThatThrownBy(() -> LlmProviderType.from("")).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> LlmProviderType.from(null)).isInstanceOf(BizException.class);
    }

    @Test
    void allTypesRequireModelName() {
        for (LlmProviderType type : LlmProviderType.values()) {
            assertThatThrownBy(() -> type.validate(" ", null))
                    .isInstanceOfSatisfying(BizException.class,
                            e -> assertThat(e.getErrCode()).isEqualTo(LlmErrors.SCHEMA_INVALID))
                    .hasMessageContaining("model_name");
            assertThatThrownBy(() -> type.validate(null, null)).isInstanceOf(BizException.class);
        }
    }

    @Test
    void explicitBaseUrlTypesFailClosedWhenMissing() {
        for (LlmProviderType type : new LlmProviderType[]{
                LlmProviderType.OPENAI_COMPATIBLE, LlmProviderType.DASHSCOPE, LlmProviderType.OLLAMA}) {
            assertThatThrownBy(() -> type.validate("qwen-max", "  "))
                    .isInstanceOfSatisfying(BizException.class,
                            e -> assertThat(e.getErrCode()).isEqualTo(LlmErrors.SCHEMA_INVALID))
                    .hasMessageContaining("base_url");
        }
    }

    @Test
    void knownVendorTypesFallBackToDefaultBaseUrl() {
        assertThat(LlmProviderType.DEEPSEEK.validate("deepseek-chat", null))
                .isEqualTo("https://api.deepseek.com/v1");
        assertThat(LlmProviderType.KIMI.validate("moonshot-v1-8k", ""))
                .isEqualTo("https://api.moonshot.cn/v1");
        assertThat(LlmProviderType.GLM.validate("glm-4", null))
                .isEqualTo("https://open.bigmodel.cn/api/paas/v4");
        assertThat(LlmProviderType.MINIMAX.validate("abab6.5s-chat", " "))
                .isEqualTo("https://api.minimax.chat/v1");
    }

    @Test
    void explicitBaseUrlWinsAndTrailingSlashNormalized() {
        assertThat(LlmProviderType.DEEPSEEK.validate("deepseek-chat", "https://mirror.example.com/v1/"))
                .isEqualTo("https://mirror.example.com/v1");
        assertThat(LlmProviderType.OLLAMA.validate("llama3", "http://127.0.0.1:11434/v1///"))
                .isEqualTo("http://127.0.0.1:11434/v1");
        assertThat(LlmProviderType.DASHSCOPE.validate("qwen-max", "https://dashscope.aliyuncs.com/compatible-mode/v1"))
                .isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1");
    }

    @Test
    void oversizedFieldsRejected() {
        assertThatThrownBy(() -> LlmProviderType.DEEPSEEK.validate("m".repeat(65), null))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> LlmProviderType.DEEPSEEK.validate("deepseek-chat", "https://h.com/" + "p".repeat(260)))
                .isInstanceOf(BizException.class);
    }
}
