package com.cosine.stock.infrastructure.storage.llm;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * 用户 LLM 配置（user_llm_configs，票16）。
 * api_key 不在此表 —— 经 user_secrets 加密存储（provider = 'llm-config:{id}'）。
 */
@Table("user_llm_configs")
public class UserLlmConfigEntity {

    @Id
    private Long id;
    private Long userId;
    private String name;
    private String providerType;
    private String baseUrl;
    private String modelName;
    /** JSONB 列，字符串形态存取（同 AuditLog.detail，见 PersistenceConfig） */
    private String params;
    private String purpose;
    private boolean enabled;
    @Column("is_default")
    private boolean defaultConfig;
    private Instant createdAt;
    private Instant updatedAt;

    public UserLlmConfigEntity(Long userId, String name, String providerType, String baseUrl,
                               String modelName, String params, String purpose, boolean enabled,
                               boolean isDefault) {
        this.userId = userId;
        this.name = name;
        this.providerType = providerType;
        this.baseUrl = baseUrl;
        this.modelName = modelName;
        this.params = params;
        this.purpose = purpose;
        this.enabled = enabled;
        this.defaultConfig = isDefault;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    @PersistenceCreator
    UserLlmConfigEntity(Long id, Long userId, String name, String providerType, String baseUrl,
                        String modelName, String params, String purpose, boolean enabled,
                        boolean defaultConfig, Instant createdAt, Instant updatedAt) {
        this.id = id;
        this.userId = userId;
        this.name = name;
        this.providerType = providerType;
        this.baseUrl = baseUrl;
        this.modelName = modelName;
        this.params = params;
        this.purpose = purpose;
        this.enabled = enabled;
        this.defaultConfig = defaultConfig;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    /** 更新业务字段（保留 id/createdAt 走 update；updatedAt 前移）。 */
    public UserLlmConfigEntity applyUpdate(String name, String providerType, String baseUrl,
                                           String modelName, String params, String purpose,
                                           boolean enabled, boolean isDefault) {
        this.name = name;
        this.providerType = providerType;
        this.baseUrl = baseUrl;
        this.modelName = modelName;
        this.params = params;
        this.purpose = purpose;
        this.enabled = enabled;
        this.defaultConfig = isDefault;
        this.updatedAt = Instant.now();
        return this;
    }

    /** 取消默认标记（同用户新默认产生时清旧）。 */
    public UserLlmConfigEntity clearDefault() {
        this.defaultConfig = false;
        this.updatedAt = Instant.now();
        return this;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getName() {
        return name;
    }

    public String getProviderType() {
        return providerType;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getModelName() {
        return modelName;
    }

    public String getParams() {
        return params;
    }

    public String getPurpose() {
        return purpose;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isDefault() {
        return defaultConfig;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
