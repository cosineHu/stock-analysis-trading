package com.cosine.stock.app.ai.executor;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.domain.setting.LlmPurpose;
import com.cosine.stock.domain.setting.LlmProviderType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * LLM 配置生效链解析（票16 AC2，§9.7-A）：
 * <ol>
 *   <li>用户 purpose 级配置（enabled）—— source = user_purpose</li>
 *   <li>用户默认配置（purpose=DEFAULT，enabled）—— source = user_default</li>
 *   <li>SYSTEM 公共模型（配置中心 llm.system.*，scope=SYSTEM；系统级 api key = env AI_API_KEY，
 *       base-url 留空时回退 env AI_BASE_URL，票04 契约）—— source = system</li>
 *   <li>落空 → Optional.empty()，由调用方决定引导错误（LlmErrors.noModelResolved()）。</li>
 * </ol>
 * 结果中的 apiKey 为解密明文，仅供进程内拼装客户端瞬时使用，禁止日志/响应输出。
 */
@Component
public class LlmResolveQryExe {

    static final String KEY_SYSTEM_BASE_URL = "llm.system.base-url";
    static final String KEY_SYSTEM_MODEL_NAME = "llm.system.model-name";

    private final LlmConfigStore configStore;
    private final LlmSystemSettings systemSettings;
    private final UserSecretProvider secretProvider;
    private final String envBaseUrl;
    private final String envModelName;
    private final String envApiKey;

    public LlmResolveQryExe(LlmConfigStore configStore,
                            LlmSystemSettings systemSettings,
                            UserSecretProvider secretProvider,
                            @Value("${AI_BASE_URL:}") String envBaseUrl,
                            @Value("${AI_MODEL_NAME:}") String envModelName,
                            @Value("${AI_API_KEY:}") String envApiKey) {
        this.configStore = configStore;
        this.systemSettings = systemSettings;
        this.secretProvider = secretProvider;
        this.envBaseUrl = envBaseUrl == null ? "" : envBaseUrl.trim();
        this.envModelName = envModelName == null ? "" : envModelName.trim();
        this.envApiKey = envApiKey == null ? "" : envApiKey.trim();
    }

    /**
     * @param configId 用户配置 id（system 层为 null）
     * @param apiKey   解密明文，仅内存瞬时使用（可能为 null，如 ollama 免密）
     */
    public record ResolvedLlm(long userId, LlmPurpose purpose, String source, Long configId,
                              String providerType, String baseUrl, String modelName, String apiKey) {
    }

    public Optional<ResolvedLlm> resolve(long userId, LlmPurpose purpose) {
        // 第 1 层：用户 purpose 级
        Optional<ResolvedLlm> byPurpose = configStore.findEnabledByPurpose(userId, purpose)
                .map(c -> fromUserConfig(userId, purpose, c, "user_purpose"));
        if (byPurpose.isPresent()) {
            return byPurpose;
        }
        // 第 2 层：用户默认
        Optional<ResolvedLlm> byDefault = configStore.findEnabledDefault(userId)
                .map(c -> fromUserConfig(userId, purpose, c, "user_default"));
        if (byDefault.isPresent()) {
            return byDefault;
        }
        // 第 3 层：SYSTEM 公共模型
        String baseUrl = systemSettings.stringValue(KEY_SYSTEM_BASE_URL).orElse(envBaseUrl);
        String modelName = systemSettings.stringValue(KEY_SYSTEM_MODEL_NAME).orElse(envModelName);
        if (!baseUrl.isBlank() && !modelName.isBlank()) {
            return Optional.of(new ResolvedLlm(userId, purpose, "system", null,
                    LlmProviderType.OPENAI_COMPATIBLE.code(), baseUrl, modelName,
                    envApiKey.isBlank() ? null : envApiKey));
        }
        // 第 4 层：落空
        return Optional.empty();
    }

    private ResolvedLlm fromUserConfig(long userId, LlmPurpose purpose,
                                       LlmConfigStore.Snapshot config, String source) {
        String apiKey = secretProvider.plainValue(userId, LlmConfigStore.secretProviderKey(config.id()))
                .orElse(null);
        return new ResolvedLlm(userId, purpose, source, config.id(), config.providerType(),
                config.baseUrl(), config.modelName(), apiKey);
    }
}
