package com.cosine.stock.app.ai.executor;

import com.cosine.stock.client.dto.LlmConfigCmd;
import com.cosine.stock.client.dto.LlmConfigVO;
import com.cosine.stock.client.exception.LlmErrors;
import com.cosine.stock.app.setting.executor.UserSecretCmdExe;
import com.cosine.stock.domain.setting.LlmPurpose;
import com.cosine.stock.domain.setting.LlmProviderType;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.llm.UserLlmConfigEntity;
import com.cosine.stock.infrastructure.storage.llm.UserLlmConfigRepository;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 用户 LLM 配置 CRUD（票16）：领域枚举 fail-closed 校验；
 * api_key 经票09 user_secrets 加密存储（provider = 'llm-config:{id}'，建行后回填），
 * API 只回掩码；密钥写读走 SECRET_WRITE/SECRET_READ 审计（UserSecretCmdExe 内置），
 * 配置增删改另记 LLM_CONFIG_CHANGE 审计。
 */
@Component
public class LlmConfigCmdExe {

    private final UserLlmConfigRepository repository;
    private final UserSecretCmdExe secrets;
    private final AuditLogRepository auditLogRepository;

    public LlmConfigCmdExe(UserLlmConfigRepository repository,
                           UserSecretCmdExe secrets,
                           AuditLogRepository auditLogRepository) {
        this.repository = repository;
        this.secrets = secrets;
        this.auditLogRepository = auditLogRepository;
    }

    @org.springframework.transaction.annotation.Transactional
    public LlmConfigVO create(long userId, LlmConfigCmd cmd) {
        Parsed parsed = parse(cmd);
        requireNameFree(userId, parsed.name(), null);
        UserLlmConfigEntity saved = repository.save(new UserLlmConfigEntity(
                userId, parsed.name(), parsed.type().code(), parsed.baseUrl(), parsed.modelName(),
                validatedParams(cmd.params()), parsed.purpose().name(),
                cmd.enabled() == null || cmd.enabled(),
                cmd.isDefault() != null && cmd.isDefault()));
        if (saved.isDefault()) {
            clearOtherDefaults(userId, saved.getId());
        }
        String masked = storeApiKey(userId, saved.getId(), cmd.apiKey());
        audit(userId, "create", saved);
        return toVO(saved, masked);
    }

    @org.springframework.transaction.annotation.Transactional
    public LlmConfigVO update(long userId, long configId, LlmConfigCmd cmd) {
        UserLlmConfigEntity existing = loadOwned(userId, configId);
        Parsed parsed = parse(cmd);
        requireNameFree(userId, parsed.name(), configId);
        existing.applyUpdate(parsed.name(), parsed.type().code(), parsed.baseUrl(), parsed.modelName(),
                validatedParams(cmd.params()), parsed.purpose().name(),
                cmd.enabled() == null || cmd.enabled(),
                cmd.isDefault() != null && cmd.isDefault());
        UserLlmConfigEntity saved = repository.save(existing);
        if (saved.isDefault()) {
            clearOtherDefaults(userId, saved.getId());
        }
        String masked = storeApiKey(userId, saved.getId(), cmd.apiKey());
        audit(userId, "update", saved);
        return toVO(saved, masked);
    }

    @org.springframework.transaction.annotation.Transactional
    public void delete(long userId, long configId) {
        UserLlmConfigEntity existing = loadOwned(userId, configId);
        repository.delete(existing);
        secrets.delete(userId, LlmConfigStore.secretProviderKey(configId));   // 孤儿密文清理 + SECRET_DELETE 审计
        audit(userId, "delete", existing);
    }

    public List<LlmConfigVO> list(long userId) {
        return repository.findByUserIdOrderByIdAsc(userId).stream()
                .map(e -> toVO(e, secrets.masked(userId, LlmConfigStore.secretProviderKey(e.getId()))
                        .orElse("")))
                .toList();
    }

    private record Parsed(String name, LlmProviderType type, String baseUrl, String modelName,
                          LlmPurpose purpose) {
    }

    /** 领域校验入口：非法 provider/purpose/必填字段在到达存储前被拒（AC1 fail-closed）。 */
    private static Parsed parse(LlmConfigCmd cmd) {
        LlmProviderType type = LlmProviderType.from(cmd.providerType());
        LlmPurpose purpose = LlmPurpose.from(cmd.purpose());
        String baseUrl = type.validate(cmd.modelName(), cmd.baseUrl());
        return new Parsed(validName(cmd.name()), type, baseUrl, cmd.modelName().trim(), purpose);
    }

    private static String validName(String name) {
        if (name == null || name.isBlank()) {
            throw LlmErrors.schemaInvalid("name", "配置名必填");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 64) {
            throw LlmErrors.schemaInvalid("name", "配置名超长（>64）");
        }
        return trimmed;
    }

    private void requireNameFree(long userId, String name, Long excludeId) {
        Optional<UserLlmConfigEntity> clash = repository.findByUserIdAndName(userId, name);
        if (clash.isPresent() && !clash.get().getId().equals(excludeId)) {
            throw LlmErrors.nameTaken(name);
        }
    }

    private void clearOtherDefaults(long userId, long keepId) {
        repository.findByUserIdOrderByIdAsc(userId).stream()
                .filter(e -> e.isDefault() && !e.getId().equals(keepId))
                .map(UserLlmConfigEntity::clearDefault)
                .forEach(repository::save);
    }

    /** api_key 加密落 user_secrets（建行后 id 已知）；空值 = 不改密钥，返回现掩码。 */
    private String storeApiKey(long userId, long configId, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            return secrets.store(userId, LlmConfigStore.secretProviderKey(configId), apiKey.trim());
        }
        return secrets.masked(userId, LlmConfigStore.secretProviderKey(configId)).orElse("");
    }

    private UserLlmConfigEntity loadOwned(long userId, long configId) {
        return repository.findByUserIdAndId(userId, configId)
                .orElseThrow(() -> LlmErrors.configNotFound(configId));
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    /** params JSONB fail-closed：非空必须为合法 JSON 对象，否则 LLM-002（而非落库 500）。 */
    private static String validatedParams(String raw) {
        String trimmed = blankToNull(raw);
        if (trimmed == null) {
            return null;
        }
        if (!trimmed.trim().startsWith("{")) {
            throw LlmErrors.schemaInvalid("params", "params 须为 JSON 对象");
        }
        try {
            new com.fasterxml.jackson.databind.ObjectMapper().readTree(trimmed);
        } catch (java.io.IOException e) {
            throw LlmErrors.schemaInvalid("params", "params 不是合法 JSON: " + e.getLocalizedMessage());
        }
        return trimmed;
    }

    private static LlmConfigVO toVO(UserLlmConfigEntity e, String maskedApiKey) {
        return new LlmConfigVO(e.getId(), e.getName(), e.getProviderType(), e.getBaseUrl(),
                e.getModelName(), e.getParams(), e.getPurpose(), e.isEnabled(), e.isDefault(),
                maskedApiKey, e.getUpdatedAt());
    }

    /** 配置增删改审计（LLM_CONFIG_CHANGE）：明细手工拼 JSON，值先过白名单（LoginQryExe 同款）。 */
    private void audit(long userId, String op, UserLlmConfigEntity e) {
        String safeName = e.getName() == null ? "" : e.getName().replaceAll("[^a-zA-Z0-9._-]", "");
        String safeProvider = e.getProviderType() == null ? "" : e.getProviderType();
        String safePurpose = e.getPurpose() == null ? "" : e.getPurpose();
        auditLogRepository.save(new AuditLog(userId, "LLM_CONFIG_CHANGE",
                "{\"op\":\"" + op + "\",\"configId\":" + e.getId()
                        + ",\"name\":\"" + safeName
                        + "\",\"providerType\":\"" + safeProvider
                        + "\",\"purpose\":\"" + safePurpose + "\"}"));
    }
}
