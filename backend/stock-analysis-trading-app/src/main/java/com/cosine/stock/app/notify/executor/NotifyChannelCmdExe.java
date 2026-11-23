package com.cosine.stock.app.notify.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.notify.gateway.NotifyGateway;
import com.cosine.stock.app.setting.executor.UserSecretCmdExe;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.client.dto.NotifyChannelCmd;
import com.cosine.stock.client.dto.NotifyChannelVO;
import com.cosine.stock.client.exception.NotifyErrors;
import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 推送渠道 CRUD + 测试消息（票17）：
 * <ul>
 *   <li>config 经领域枚举 {@link ChannelType} fail-closed 校验（AC1：缺字段/错类型/未知字段
 *       均 NOTIFY-002 拒绝）；</li>
 *   <li>敏感子集（AC2 模型决策 —— 整体式 secret：一个渠道的全部敏感字段打包为一个 JSON
 *       secret）加密入票09 user_secrets，provider = 'notify-channel:{id}'；库内 config
 *       JSON 只含非敏感字段 + "secret_ref":"notify-channel:{id}" 引用，无明文密钥；</li>
 *   <li>测试端点解析 secret 后直投网关（绕路由/throttle/免打扰 —— 测试消息必须可达），
 *       网关失败以 ok=false 表达，不向客户端抛 500（AC3）；</li>
 *   <li>渠道增删改记 NOTIFY_CHANNEL_CHANGE 审计；密钥写读删审计由 UserSecretCmdExe 内置。</li>
 * </ul>
 */
@Component
public class NotifyChannelCmdExe {

    /** 测试消息结果（AC3）：失败以 ok=false 表达。 */
    public record TestResult(boolean ok, String error, long latencyMs) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    static final String SECRET_REF_FIELD = "secret_ref";

    private final NotificationChannelRepository repository;
    private final UserSecretCmdExe secrets;
    private final UserSecretProvider secretProvider;
    private final AuditLogRepository auditLogRepository;
    /**
     * 路由引用清理（M111）：删渠道时把它从本人路由的 channel_ids 摘掉，并删掉
     * 摘空的整行——否则会留下「永远发不出、又无法再保存」的空壳路由
     * （PUT 侧 NOTIFY-006 拒绝空集合，用户自己收拾不了）。
     */
    private final NotificationRouteStore routeStore;
    private final Map<ChannelType, NotifyGateway> gateways = new LinkedHashMap<>();

    public NotifyChannelCmdExe(NotificationChannelRepository repository,
                               UserSecretCmdExe secrets,
                               UserSecretProvider secretProvider,
                               AuditLogRepository auditLogRepository,
                               NotificationRouteStore routeStore,
                               List<NotifyGateway> gatewayList) {
        this.repository = repository;
        this.secrets = secrets;
        this.secretProvider = secretProvider;
        this.auditLogRepository = auditLogRepository;
        this.routeStore = routeStore;
        for (NotifyGateway gateway : gatewayList) {
            gateway.supports().forEach(type -> gateways.put(type, gateway));
        }
    }

    @Transactional
    public NotifyChannelVO create(long userId, NotifyChannelCmd cmd) {
        Parsed parsed = parse(cmd);
        requireNameFree(userId, parsed.name(), null);
        // 先落行拿 id（secret_ref 引用 id），同事务内回填 config
        NotificationChannelEntity saved = repository.save(new NotificationChannelEntity(
                userId, parsed.type().code(), parsed.name(), "{}", cmd.enabled() == null || cmd.enabled()));
        if (!parsed.sensitiveJson().isEmpty()) {
            secrets.store(userId, secretProviderKey(saved.getId()), parsed.sensitiveJson());
        }
        String configJson = withSecretRef(parsed.nonSensitive(), secretRef(saved.getId()));
        saved.applyUpdate(parsed.type().code(), parsed.name(), configJson, saved.isEnabled());
        saved = repository.save(saved);
        audit(userId, "create", saved);
        return toVO(saved);
    }

    @Transactional
    public NotifyChannelVO update(long userId, long channelId, NotifyChannelCmd cmd) {
        NotificationChannelEntity existing = loadOwned(userId, channelId);
        Parsed parsed = parse(cmd);
        requireNameFree(userId, parsed.name(), channelId);
        // 敏感子集空值 = 不改密钥（保留原 secret 引用）；非空 = 覆盖写
        if (!parsed.sensitiveJson().isEmpty()) {
            secrets.store(userId, secretProviderKey(channelId), parsed.sensitiveJson());
        }
        String configJson = withSecretRef(parsed.nonSensitive(), secretRef(channelId));
        existing.applyUpdate(parsed.type().code(), parsed.name(), configJson,
                cmd.enabled() == null || cmd.enabled());
        NotificationChannelEntity saved = repository.save(existing);
        audit(userId, "update", saved);
        return toVO(saved);
    }

    @Transactional
    public void delete(long userId, long channelId) {
        NotificationChannelEntity existing = loadOwned(userId, channelId);
        repository.delete(existing);
        secrets.delete(userId, secretProviderKey(channelId));   // 孤儿密文清理 + SECRET_DELETE 审计
        routeStore.removeChannelFromAllRoutes(userId, channelId);   // M111：路由引用清理
        audit(userId, "delete", existing);
    }

    public List<NotifyChannelVO> list(long userId) {
        return repository.findByUserIdOrderByIdAsc(userId).stream().map(this::toVO).toList();
    }

    /** 测试消息（AC3）：解密 secret → 网关直投；网关失败 ok=false，不抛 500。 */
    public TestResult testSend(long userId, long channelId) {
        NotificationChannelEntity entity = loadOwned(userId, channelId);
        ChannelType type = ChannelType.from(entity.getChannelType());
        NotifyGateway gateway = gateways.get(type);
        if (gateway == null) {
            return new TestResult(false, "该渠道类型无可用网关: " + type.code(), 0);
        }
        Map<String, String> config;
        try {
            config = configMapFromJson(entity.getConfig());
        } catch (BizException e) {
            return new TestResult(false, e.getMessage(), 0);
        }
        String secret = secretProvider.plainValue(userId, secretProviderKey(channelId))
                .map(NotifyChannelCmdExe::extractSecretJson)
                .orElse(null);
        NotifyGateway.Delivery delivery = new NotifyGateway.Delivery(channelId, type, config, secret,
                EventType.TEST, "测试消息", "渠道 [" + entity.getName() + "] 连通性测试（票17）");
        NotifyGateway.SendResult result = gateway.send(delivery);
        return new TestResult(result.ok(), result.error(), result.latencyMs());
    }

    // ---- 解析与 schema 校验（AC1） ----

    record Parsed(String name, ChannelType type, Map<String, String> nonSensitive,
                  String sensitiveJson) {
    }

    static Parsed parse(NotifyChannelCmd cmd) {
        ChannelType type = ChannelType.from(cmd.channelType());
        String name = validName(cmd.name());
        Map<String, String> config = scalarConfig(cmd.config());
        Map<String, String> normalized = type.validate(config);
        Map<String, String> sensitive = new TreeMap<>();
        for (String field : type.sensitiveFields()) {
            String value = normalized.get(field);
            if (value != null && !value.isBlank()) {
                sensitive.put(field, value);
            }
        }
        Map<String, String> nonSensitive = new LinkedHashMap<>(normalized);
        type.sensitiveFields().forEach(nonSensitive::remove);   // 敏感值绝不入 config（AC2）
        return new Parsed(name, type, nonSensitive, writeJson(sensitive));
    }

    /**
     * cmd.config（JSON 对象反序列化的 Map）→ 扁平字符串 Map；嵌套/数组 = 错类型 → NOTIFY-002。
     * 空 config 不在此拒绝：缺必填由各类型 validate fail-closed 拒（webhook 缺 url/
     * email 缺 smtp 同样 NOTIFY-002），而 web_push（票 M9-06）本就无 per-channel 字段，
     * 空配置是其唯一合法形态。
     */
    static Map<String, String> scalarConfig(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        raw.forEach((name, value) -> {
            if (value instanceof Map || value instanceof List) {
                throw NotifyErrors.schemaInvalid(name, "仅允许标量值（字符串/数字/布尔）");
            }
            out.put(name, value == null ? "" : String.valueOf(value));
        });
        return out;
    }

    /** 库内 config JSON（jsonb 字符串形态）→ 扁平 Map（投递/测试时读取用）。 */
    static Map<String, String> configMapFromJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        JsonNode root;
        try {
            root = JSON.readTree(raw);
        } catch (IOException e) {
            throw NotifyErrors.schemaInvalid("config", "不是合法 JSON: " + e.getLocalizedMessage());
        }
        if (!root.isObject()) {
            throw NotifyErrors.schemaInvalid("config", "config 须为 JSON 对象");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = root.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> field = it.next();
            JsonNode value = field.getValue();
            out.put(field.getKey(), value.isValueNode() ? value.asText() : value.toString());
        }
        return out;
    }

    /**
     * 敏感 secret 是打包 JSON（{"secret":...}/{"password":...}），取唯一字段值；非 JSON 按原文。
     * 与 NotifyDispatchExe.secretValueOf 同语义——修改时两处同步（email 渠道存的是 password 字段）。
     */
    private static String extractSecretJson(String secretJson) {
        try {
            JsonNode root = JSON.readTree(secretJson);
            if (root.isObject()) {
                var names = root.fieldNames();
                if (names.hasNext()) {
                    return root.get(names.next()).asText();
                }
            }
        } catch (IOException ignored) {
            // 非 JSON（历史遗留）按原文处理
        }
        return secretJson;
    }

    private static String validName(String name) {
        if (name == null || name.isBlank()) {
            throw NotifyErrors.schemaInvalid("name", "渠道名必填");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 64) {
            throw NotifyErrors.schemaInvalid("name", "渠道名超长（>64）");
        }
        return trimmed;
    }

    private void requireNameFree(long userId, String name, Long excludeId) {
        Optional<NotificationChannelEntity> clash = repository.findByUserIdAndName(userId, name);
        if (clash.isPresent() && !clash.get().getId().equals(excludeId)) {
            throw NotifyErrors.nameTaken(name);
        }
    }

    private NotificationChannelEntity loadOwned(long userId, long channelId) {
        return repository.findByUserIdAndId(userId, channelId)
                .orElseThrow(() -> NotifyErrors.channelNotFound(channelId));
    }

    /** user_secrets provider 约定（票09 体系复用）：notify-channel:{id}。 */
    static String secretProviderKey(long channelId) {
        return "notify-channel:" + channelId;
    }

    private static String secretRef(long channelId) {
        return secretProviderKey(channelId);
    }

    /** config JSON = 非敏感字段 + secret_ref 引用（AC2：无明文密钥）。 */
    static String withSecretRef(Map<String, String> nonSensitive, String ref) {
        Map<String, Object> out = new LinkedHashMap<>(nonSensitive);
        out.put(SECRET_REF_FIELD, ref);
        return writeJson(out);
    }

    private static String writeJson(Map<String, ?> map) {
        try {
            return JSON.writeValueAsString(map);
        } catch (IOException e) {
            throw new IllegalStateException("config serialization failed", e);
        }
    }

    private NotifyChannelVO toVO(NotificationChannelEntity e) {
        boolean hasSecret = !secrets.masked(e.getUserId(), secretProviderKey(e.getId())).orElse("").isEmpty();
        return new NotifyChannelVO(e.getId(), e.getName(), e.getChannelType(), e.getConfig(),
                e.isEnabled(), hasSecret, e.getUpdatedAt());
    }

    /** 渠道增删改审计（NOTIFY_CHANNEL_CHANGE）：手工拼 JSON，值先过白名单（LoginQryExe 同款）。 */
    private void audit(long userId, String op, NotificationChannelEntity e) {
        String safeName = e.getName() == null ? "" : e.getName().replaceAll("[^a-zA-Z0-9._-]", "");
        String safeType = e.getChannelType() == null ? "" : e.getChannelType();
        auditLogRepository.save(new AuditLog(userId, "NOTIFY_CHANNEL_CHANGE",
                "{\"op\":\"" + op + "\",\"channelId\":" + e.getId()
                        + ",\"name\":\"" + safeName + "\",\"channelType\":\"" + safeType + "\"}"));
    }
}
