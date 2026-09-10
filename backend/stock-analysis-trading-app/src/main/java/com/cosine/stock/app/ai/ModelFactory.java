package com.cosine.stock.app.ai;

import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

/**
 * 四专家共享 Model 装配（票 M5-01 ①）：.env 三变量（AI_API_KEY/AI_BASE_URL/AI_MODEL_NAME）
 * → {@link OpenAIChatModel}（builder().apiKey/baseUrl/modelName，沿袭 M0 冒烟直读 env 的口径）。
 *
 * <p>单例语义：{@code @Bean} 默认 singleton——Model 无状态（每次调用独立 stream），四专家安全
 * 共享同一实例（research 结论 5）。本 bean 装配成功时，agentscope openai starter 的
 * {@code @ConditionalOnMissingBean(Model)} 自动让位，全容器仅此一个 Model。
 *
 * <p>缺任一变量 → 本 bean 不装配；starter 兜底装配空 key 实例，消费方沿用
 * {@code AiPingQryExe} 的 fail-closed 口径（key 缺失 → 引导报错，不抛堆栈）。
 */
@Configuration(proxyBeanMethods = false)
public class ModelFactory {

    @Bean
    @Conditional(ModelFactory.AiEnvConfigured.class)
    public Model expertModel(@Value("${AI_API_KEY:}") String apiKey,
                             @Value("${AI_BASE_URL:}") String baseUrl,
                             @Value("${AI_MODEL_NAME:}") String modelName) {
        return build(apiKey, baseUrl, modelName);
    }

    /** 三参装配（static 便于单元测试直构；stream=false：结构化输出走非流式 JSON）。 */
    static OpenAIChatModel build(String apiKey, String baseUrl, String modelName) {
        return OpenAIChatModel.builder()
                .apiKey(apiKey == null ? "" : apiKey.trim())
                .baseUrl(baseUrl == null ? "" : baseUrl.trim())
                .modelName(modelName == null ? "" : modelName.trim())
                .stream(false)
                .build();
    }

    /** 三变量齐备判定（任一空白/缺失即视为未配置）。 */
    public static boolean isConfigured(String apiKey, String baseUrl, String modelName) {
        return StringUtils.hasText(apiKey) && StringUtils.hasText(baseUrl) && StringUtils.hasText(modelName);
    }

    /** 三变量齐备才装配（condition 装配开关；直读 env，不经 agentscope.* 属性中转）。 */
    static class AiEnvConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            return isConfigured(env.getProperty("AI_API_KEY"),
                    env.getProperty("AI_BASE_URL"),
                    env.getProperty("AI_MODEL_NAME"));
        }
    }
}
