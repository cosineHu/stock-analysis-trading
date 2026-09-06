package com.cosine.stock.app.ai.executor;

import com.cosine.stock.domain.setting.LlmPurpose;

import java.util.List;
import java.util.Optional;

/**
 * LLM 配置读取端口（票16）：解析链与测试端点对配置存储的最小依赖面。
 * 实现见 {@link UserLlmConfigStore}（Spring Data 版）；单测用假实现逐级回退。
 * 约定：{@link #findEnabledByPurpose} / {@link #findEnabledDefault}（生效链）
 * 只返回 enabled = true 的配置；{@link #findById} 不过滤——显式按 id 的
 * 连通性测试允许对停用配置执行（先测试后启用）。
 */
public interface LlmConfigStore {

    /** api_key 在 user_secrets 体系中的 provider 约定（票09 密钥体系复用）。 */
    static String secretProviderKey(long configId) {
        return "llm-config:" + configId;
    }

    Optional<Snapshot> findById(long userId, long configId);

    /** 该用途下启用的配置（多条时默认标记优先、新者优先）。 */
    Optional<Snapshot> findEnabledByPurpose(long userId, LlmPurpose purpose);

    /** 用户默认（purpose = DEFAULT 且启用；多条时默认标记优先、新者优先）。 */
    Optional<Snapshot> findEnabledDefault(long userId);

    List<Snapshot> listByUser(long userId);

    /** 配置的非敏感快照（无 api_key 字段——明文密钥只经 UserSecretProvider 瞬时取用）。 */
    record Snapshot(long id, String name, String providerType, String baseUrl,
                    String modelName, LlmPurpose purpose, boolean isDefault) {
    }
}
