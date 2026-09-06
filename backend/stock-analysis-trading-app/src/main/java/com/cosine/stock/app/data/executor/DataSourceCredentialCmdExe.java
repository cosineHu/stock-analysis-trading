package com.cosine.stock.app.data.executor;

import com.cosine.stock.app.setting.executor.UserSecretCmdExe;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.client.dto.DataSourceCmd;
import com.cosine.stock.client.dto.DataSourceVO;
import com.cosine.stock.client.exception.DataSourceErrors;
import com.cosine.stock.domain.data.DataSourceType;
import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.LimitOffset;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.datasource.SysDataSourcePoolStore;
import com.cosine.stock.infrastructure.storage.datasource.UserDataSourceEntity;
import com.cosine.stock.infrastructure.storage.datasource.UserDataSourceRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 用户数据源凭证 CRUD + 能力探测 + 捐赠（票18）：
 * <ul>
 *   <li>provider/tier 经领域枚举 {@link DataSourceType} fail-closed 校验（AC1）；</li>
 *   <li>api key 经票09 user_secrets 加密存储（provider = 'datasource:{id}'），API 只回掩码；
 *       密钥写读删审计由 UserSecretCmdExe 内置，配置增删改另记 DATA_SOURCE_CHANGE 审计；</li>
 *   <li>capabilities JSONB 只能由 probe 回写（Cmd 无此字段，手工不可写；探测失败
 *       以 {valid:false,error} 表达，不向客户端抛 500）；</li>
 *   <li>probe 按档位打真实上游最小请求（tickflow：有 quote.batch 档打 /v1/quotes 单标的，
 *       none/free 档打 /v1/klines/batch 单标的；fuyao：snapshotAllMarket limit=1&offset=1），
 *       成功回写该档能力清单（tickflow 能力集来自 vendored tiers 表）；</li>
 *   <li>donate（opt-in）：把本数据源 key 加密入 sys_data_source_pool（donated_by 登记贡献标记），
 *       池条目仅管理员可见元数据。</li>
 * </ul>
 */
@Component
public class DataSourceCredentialCmdExe {

    /** 探测结果（AC2）：失败以 valid=false 表达，不抛 500。 */
    public record ProbeResult(boolean valid, String error, String capabilities) {
    }

    /** 最小探测标的（贵州茅台，流动性最好，任何档位都有历史K）。 */
    static final String PROBE_SYMBOL = "600519.SH";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final UserDataSourceRepository repository;
    private final UserSecretCmdExe secrets;
    private final UserSecretProvider secretProvider;
    private final SysDataSourcePoolStore poolStore;
    private final com.cosine.stock.infrastructure.security.SecretCrypto crypto;
    private final TickFlowClient tickFlowClient;
    private final FuyaoClient fuyaoClient;
    private final RateLimitTierTable tierTable;
    private final AuditLogRepository auditLogRepository;

    public DataSourceCredentialCmdExe(UserDataSourceRepository repository,
                                      UserSecretCmdExe secrets,
                                      UserSecretProvider secretProvider,
                                      SysDataSourcePoolStore poolStore,
                                      com.cosine.stock.infrastructure.security.SecretCrypto crypto,
                                      TickFlowClient tickFlowClient,
                                      FuyaoClient fuyaoClient,
                                      RateLimitTierTable tierTable,
                                      AuditLogRepository auditLogRepository) {
        this.repository = repository;
        this.secrets = secrets;
        this.secretProvider = secretProvider;
        this.poolStore = poolStore;
        this.crypto = crypto;
        this.tickFlowClient = tickFlowClient;
        this.fuyaoClient = fuyaoClient;
        this.tierTable = tierTable;
        this.auditLogRepository = auditLogRepository;
    }

    // ---------------- CRUD（AC1） ----------------

    @org.springframework.transaction.annotation.Transactional
    public DataSourceVO create(long userId, DataSourceCmd cmd) {
        Parsed parsed = parse(cmd);
        requireNameFree(userId, parsed.name(), null);
        UserDataSourceEntity saved = repository.save(new UserDataSourceEntity(
                userId, parsed.type().code(), parsed.name(), parsed.tier(),
                cmd.enabled() == null || cmd.enabled()));
        storeKey(userId, saved.getId(), cmd.apiKey());
        audit(userId, "create", saved);
        return toVO(userId, saved);
    }

    @org.springframework.transaction.annotation.Transactional
    public DataSourceVO update(long userId, long dataSourceId, DataSourceCmd cmd) {
        UserDataSourceEntity existing = loadOwned(userId, dataSourceId);
        Parsed parsed = parse(cmd);
        requireNameFree(userId, parsed.name(), dataSourceId);
        existing.applyUpdate(parsed.type().code(), parsed.name(), parsed.tier(),
                cmd.enabled() == null || cmd.enabled());
        UserDataSourceEntity saved = repository.save(existing);
        storeKey(userId, saved.getId(), cmd.apiKey());
        audit(userId, "update", saved);
        return toVO(userId, saved);
    }

    @org.springframework.transaction.annotation.Transactional
    public void delete(long userId, long dataSourceId) {
        UserDataSourceEntity existing = loadOwned(userId, dataSourceId);
        repository.delete(existing);
        secrets.delete(userId, DataSourceType.secretProviderKey(dataSourceId));   // 孤儿密文清理
        audit(userId, "delete", existing);
    }

    public List<DataSourceVO> list(long userId) {
        return repository.findByUserIdOrderByIdAsc(userId).stream()
                .map(e -> toVO(userId, e))
                .toList();
    }

    // ---------------- probe（AC2） ----------------

    /**
     * 按档位探测用户凭证的实际能力并回写 capabilities。
     * 探测属用户触发的按需取数 —— 允许解密用户 key（仅此瞬间）；失败 valid=false。
     */
    public ProbeResult probe(long userId, long dataSourceId) {
        UserDataSourceEntity entity = loadOwned(userId, dataSourceId);
        DataSourceType type = DataSourceType.from(entity.getProvider());
        String key = secretProvider.plainValue(userId, DataSourceType.secretProviderKey(dataSourceId))
                .orElse(null);
        String capabilitiesJson = switch (type) {
            case TICKFLOW -> probeTickFlow(entity.getTier(), key);
            case FUYAO -> probeFuyao(entity.getTier(), key);
        };
        entity.applyCapabilities(capabilitiesJson);
        repository.save(entity);
        boolean valid = parseValid(capabilitiesJson);
        auditLogRepository.save(new AuditLog(userId, "DATA_SOURCE_PROBE",
                "{\"dataSourceId\":" + dataSourceId + ",\"provider\":\"" + type.code()
                        + "\",\"valid\":" + valid + "}"));
        return new ProbeResult(valid, parseError(capabilitiesJson), capabilitiesJson);
    }

    /** tickflow：付费档（starter+，有 quote.batch）打批量快照；none/free 档打批量日K（free-api 通道）。 */
    private String probeTickFlow(String tier, String apiKey) {
        boolean paidQuote = tierTable.tryResolve(tier, TickFlowClient.CAP_QUOTE_BATCH).isPresent();
        try {
            if (paidQuote) {
                tickFlowClient.quotesBatch(apiKey, List.of(PROBE_SYMBOL));
            } else {
                tickFlowClient.dailyBatch(apiKey, List.of(PROBE_SYMBOL), 1, null, null);
            }
            return writeJson(true, "tickflow", tier, null, tierTable.capabilities(tier));
        } catch (RuntimeException upstream) {
            return writeJson(false, "tickflow", tier, sanitized(upstream.getMessage()), Set.of());
        }
    }

    /** fuyao：全市场快照 limit=1&offset=1 最小探测；成功 ⇒ snapshot 能力。 */
    private String probeFuyao(String tier, String apiKey) {
        try {
            Optional<com.fasterxml.jackson.databind.JsonNode> data =
                    fuyaoClient.snapshotAllMarket(apiKey, new LimitOffset(1, 1));
            if (data.isPresent()) {
                return writeJson(true, "fuyao", tier, null, Set.of("snapshot.all_market"));
            }
            return writeJson(false, "fuyao", tier, "snapshot not ready (3002)", Set.of());
        } catch (RuntimeException upstream) {
            return writeJson(false, "fuyao", tier, sanitized(upstream.getMessage()), Set.of());
        }
    }

    // ---------------- donate（AC6） ----------------

    /** opt-in 捐赠：key 加密入 sys_data_source_pool（donated_by=贡献者），登记 donated 标记。 */
    @org.springframework.transaction.annotation.Transactional
    public long donate(long userId, long dataSourceId) {
        UserDataSourceEntity entity = loadOwned(userId, dataSourceId);
        if (entity.isDonated()) {
            throw DataSourceErrors.alreadyDonated(dataSourceId);
        }
        String plaintext = secretProvider
                .plainValue(userId, DataSourceType.secretProviderKey(dataSourceId))
                .orElseThrow(() -> DataSourceErrors.keyRequired(dataSourceId));
        var encrypted = crypto.encrypt(plaintext);
        long poolId = poolStore.insertDonated(entity.getProvider(), entity.getName(),
                encrypted.ciphertext(), encrypted.iv(), encrypted.authTag(), encrypted.keyVersion(),
                userId);
        entity.markDonated();
        repository.save(entity);
        audit(userId, "donate", entity);
        return poolId;
    }

    // ---------------- 内部 ----------------

    private record Parsed(String name, DataSourceType type, String tier) {
    }

    private static Parsed parse(DataSourceCmd cmd) {
        DataSourceType type = DataSourceType.from(cmd.provider());
        String tier = type.validateTier(cmd.tier());
        return new Parsed(validName(cmd.name()), type, tier);
    }

    private static String validName(String name) {
        if (name == null || name.isBlank()) {
            throw DataSourceErrors.schemaInvalid("name", "数据源名称必填");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 64) {
            throw DataSourceErrors.schemaInvalid("name", "数据源名称超长（>64）");
        }
        return trimmed;
    }

    private void requireNameFree(long userId, String name, Long excludeId) {
        Optional<UserDataSourceEntity> clash = repository.findByUserIdAndName(userId, name);
        if (clash.isPresent() && !clash.get().getId().equals(excludeId)) {
            throw DataSourceErrors.nameTaken(name);
        }
    }

    /** api key 加密落 user_secrets（建行后 id 已知）；空值 = 不改密钥。 */
    private void storeKey(long userId, long dataSourceId, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            secrets.store(userId, DataSourceType.secretProviderKey(dataSourceId), apiKey.trim());
        }
    }

    private UserDataSourceEntity loadOwned(long userId, long dataSourceId) {
        return repository.findByUserIdAndId(userId, dataSourceId)
                .orElseThrow(() -> DataSourceErrors.sourceNotFound(dataSourceId));
    }

    private DataSourceVO toVO(long userId, UserDataSourceEntity e) {
        String masked = secrets.masked(userId, DataSourceType.secretProviderKey(e.getId())).orElse("");
        return new DataSourceVO(e.getId(), e.getName(), e.getProvider(), e.getTier(),
                e.getCapabilities(), e.isEnabled(), e.isDonated(), !masked.isEmpty(), masked,
                e.getUpdatedAt());
    }

    private static String writeJson(boolean valid, String provider, String tier,
                                    String error, Set<String> capabilities) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"valid\":").append(valid);
        sb.append(",\"provider\":\"").append(provider).append("\"");
        if (tier != null) {
            sb.append(",\"tier\":\"").append(tier).append("\"");
        }
        if (error != null) {
            sb.append(",\"error\":\"").append(error).append("\"");
        }
        sb.append(",\"capabilities\":[");
        for (String it : new TreeSet<>(capabilities)) {
            sb.append('"').append(it).append('"').append(',');
        }
        if (!capabilities.isEmpty()) {
            sb.setLength(sb.length() - 1);
        }
        sb.append("]}");
        return sb.toString();
    }

    private static boolean parseValid(String capabilitiesJson) {
        try {
            return JSON.readTree(capabilitiesJson).path("valid").asBoolean(false);
        } catch (IOException e) {
            return false;
        }
    }

    private static String parseError(String capabilitiesJson) {
        try {
            return JSON.readTree(capabilitiesJson).path("error").asText(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** 上游错误信息脱敏（防 key/内网细节回显入 capabilities JSONB）+ 截断。 */
    private static String sanitized(String raw) {
        String safe = raw == null ? "unknown" : raw.replaceAll("[^a-zA-Z0-9 .:_,=-]", " ");
        return safe.length() > 200 ? safe.substring(0, 200) : safe;
    }

    /** 配置增删改/捐赠审计（DATA_SOURCE_CHANGE）：明细手工拼 JSON，值先过白名单。 */
    private void audit(long userId, String op, UserDataSourceEntity e) {
        String safeName = e.getName() == null ? "" : e.getName().replaceAll("[^a-zA-Z0-9._-]", "");
        String safeProvider = e.getProvider() == null ? "" : e.getProvider();
        String safeTier = e.getTier() == null ? "" : e.getTier();
        auditLogRepository.save(new AuditLog(userId, "DATA_SOURCE_CHANGE",
                "{\"op\":\"" + op + "\",\"dataSourceId\":" + e.getId()
                        + ",\"name\":\"" + safeName
                        + "\",\"provider\":\"" + safeProvider
                        + "\",\"tier\":\"" + safeTier
                        + "\",\"donated\":" + e.isDonated() + "}"));
    }
}
