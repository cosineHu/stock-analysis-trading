package com.cosine.stock.infrastructure.storage.datasource;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * 用户数据源配置（user_data_sources，票18）。
 * api key 不在此表 —— 经 user_secrets 加密存储（provider = 'datasource:{id}'）；
 * capabilities 为 JSONB（字符串形态存取，见 PersistenceConfig），仅由 probe 回写。
 */
@Table("user_data_sources")
public class UserDataSourceEntity {

    @Id
    private Long id;
    private Long userId;
    private String provider;
    private String name;
    private String tier;
    /** JSONB 列，字符串形态存取（同 AuditLog.detail / UserLlmConfigEntity.params）。 */
    private String capabilities;
    private boolean enabled;
    private boolean donated;
    private Instant createdAt;
    private Instant updatedAt;

    public UserDataSourceEntity(Long userId, String provider, String name, String tier,
                                boolean enabled) {
        this.userId = userId;
        this.provider = provider;
        this.name = name;
        this.tier = tier;
        this.enabled = enabled;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    @PersistenceCreator
    UserDataSourceEntity(Long id, Long userId, String provider, String name, String tier,
                         String capabilities, boolean enabled, boolean donated,
                         Instant createdAt, Instant updatedAt) {
        this.id = id;
        this.userId = userId;
        this.provider = provider;
        this.name = name;
        this.tier = tier;
        this.capabilities = capabilities;
        this.enabled = enabled;
        this.donated = donated;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    /** 更新业务字段（保留 id/createdAt；capabilities 不在此改 —— 仅 probe 回写）。 */
    public UserDataSourceEntity applyUpdate(String provider, String name, String tier, boolean enabled) {
        this.provider = provider;
        this.name = name;
        this.tier = tier;
        this.enabled = enabled;
        this.updatedAt = Instant.now();
        return this;
    }

    /** probe 回写能力探测结果（唯一合法写入口，票18 AC2）。 */
    public UserDataSourceEntity applyCapabilities(String capabilitiesJson) {
        this.capabilities = capabilitiesJson;
        this.updatedAt = Instant.now();
        return this;
    }

    /** opt-in 捐入全局池（登记贡献标记，票18 AC6）。 */
    public UserDataSourceEntity markDonated() {
        this.donated = true;
        this.updatedAt = Instant.now();
        return this;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getProvider() {
        return provider;
    }

    public String getName() {
        return name;
    }

    public String getTier() {
        return tier;
    }

    public String getCapabilities() {
        return capabilities;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isDonated() {
        return donated;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
