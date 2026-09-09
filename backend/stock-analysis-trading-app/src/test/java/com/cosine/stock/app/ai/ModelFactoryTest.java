package com.cosine.stock.app.ai;

import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M5-01 ①：ModelFactory 三参装配 + 装配开关判定。
 * 单例复用语义由 {@code @Bean} singleton scope + starter
 * {@code @ConditionalOnMissingBean(Model)} back-off 保证（见 ModelFactory javadoc），
 * 此处钉装配决策与构建产物形态。纯 JVM，不依赖 Spring/LLM。
 */
class ModelFactoryTest {

    @Test
    void buildsOpenAiCompatibleModelFromThreeParams() {
        OpenAIChatModel model = ModelFactory.build("sk-test", " http://127.0.0.1:9990/v1 ", " test-model ");
        assertThat(model).isNotNull();
        assertThat(model).isInstanceOf(Model.class);
        assertThat(model.getModelName()).isEqualTo("test-model");   // 首尾裁剪生效
    }

    @Test
    void buildIsDeterministicForSameParams() {
        // 复用语义前提：无状态构建——同参两次构建同 modelName；实例交由 Spring singleton 缓存共享
        OpenAIChatModel first = ModelFactory.build("k", "http://u", "m");
        OpenAIChatModel second = ModelFactory.build("k", "http://u", "m");
        assertThat(first.getModelName()).isEqualTo(second.getModelName());
    }

    @Test
    void toleratesNullParamsWithoutThrowing() {
        // 缺变量场景不在此抛（fail-closed 交给装配开关与消费方引导错误）
        assertThat(ModelFactory.build(null, null, null)).isNotNull();
    }

    @Test
    void configuredRequiresAllThreeVars() {
        assertThat(ModelFactory.isConfigured("key", "http://base", "model")).isTrue();
        assertThat(ModelFactory.isConfigured("", "http://base", "model")).isFalse();
        assertThat(ModelFactory.isConfigured("key", "", "model")).isFalse();
        assertThat(ModelFactory.isConfigured("key", "http://base", "")).isFalse();
        assertThat(ModelFactory.isConfigured(" ", "http://base", "model")).isFalse();
        assertThat(ModelFactory.isConfigured(null, "http://base", "model")).isFalse();
    }
}
