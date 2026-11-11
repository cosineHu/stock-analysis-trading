package com.cosine.stock.app.factor;

import com.cosine.stock.domain.factor.CompiledFormula;
import com.cosine.stock.domain.factor.CustomFactorRecord;
import com.cosine.stock.domain.factor.CustomFactorSpecs;
import com.cosine.stock.domain.factor.FactorDsl;
import com.cosine.stock.domain.factor.FactorLifecycle;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;
import com.cosine.stock.infrastructure.storage.factor.CustomFactorRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * 自定义/复合因子用户态（票 M4-06，TSP api/factors.py P3 CRUD + store.py
 * 生命周期的 app 编排）：创建/编辑/删除/状态/分组 + 注册表运行期同步。
 *
 * <p><b>注册表同步语义</b>（store.py 对应）：保存 = 编译/成员/环校验通过后
 * {@code registry.register}（版本门禁 fail-closed）；状态/分组变更 = 先
 * unregister 再 register（元数据变更不提升版本——api/factors.py 同款注释）；
 * 删除 = unregister + 行删除（引用检查在 executor 先行）。
 *
 * <p><b>启动装载</b>（store.py load_into_registry 对应）：全部用户的定义按 id
 * 序装载（active 与否都装载——status 只联动 stability 元数据，trial/检验对
 * draft 同样可用）；链式引用多轮延迟重试（composite→custom，3 轮封顶）；
 * 单个失败告警跳过不阻塞启动（插件隔离要求）。
 *
 * <p><b>与 TSP 的偏差（声明）</b>：① TSP 保存前有 {@code _trial_nonempty}
 * 门禁（最近 40 交易日非空输出）；本票按工单口径只做编译期校验（可编译 +
 * 依赖存在 + 无环）——行情面缺席时保存门禁会让功能整体不可用，非空性留给
 * trial 端点判别。② 引用检查扫描本表他行（formula/members 文本含运行期 id），
 * 无 TSP strategies 目录面（本仓策略系统不引用自定义因子，删检查域相应收窄）。
 */
@Component
public class CustomFactorExe {

    private static final Logger log = LoggerFactory.getLogger(CustomFactorExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Double>> MEMBERS_TYPE = new TypeReference<>() {
    };

    /** 业务失败（控制器映射 400/404/409；409 携带引用清单——TSP detail.references）。 */
    public static class CustomFactorException extends RuntimeException {
        private final int status;
        private final List<String> references;

        public CustomFactorException(int status, String message) {
            this(status, message, List.of());
        }

        public CustomFactorException(int status, String message, List<String> references) {
            super(message);
            this.status = status;
            this.references = references;
        }

        public int status() {
            return status;
        }

        public List<String> references() {
            return references;
        }
    }

    private final CustomFactorRepository repository;
    private final FactorRegistry registry;

    public CustomFactorExe(CustomFactorRepository repository, FactorRegistry registry) {
        this.repository = repository;
        this.registry = registry;
    }

    // ── 启动装载 ─────────────────────────────────────────────────────────

    /** 启动后装载全部用户定义进注册表（多轮延迟重试解链式引用）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void loadIntoRegistryOnStartup() {
        List<CustomFactorRepository.CustomFactorRow> rows = repository.listAll();
        List<CustomFactorRepository.CustomFactorRow> pending = new ArrayList<>(rows);
        List<String> loaded = new ArrayList<>();
        for (int round = 0; round < 3 && !pending.isEmpty(); round++) {
            List<CustomFactorRepository.CustomFactorRow> deferred = new ArrayList<>();
            for (CustomFactorRepository.CustomFactorRow row : pending) {
                try {
                    registry.register(toSpec(row));
                    loaded.add(row.factorId());
                } catch (RuntimeException e) {
                    // custom/composite 链式引用（uf→uf / uf→cf / cf→cf）都可能在多轮
                    // 装载序里前向引用未注册依赖——统一延迟重试，不再只豁免 composite
                    boolean chainable = "custom".equals(row.kind())
                            || "composite".equals(row.kind());
                    if (round < 2 && chainable) {
                        deferred.add(row);
                    } else {
                        log.warn("custom factor 注册失败 {}: {}", row.factorId(), e.getMessage());
                    }
                }
            }
            pending = deferred;
        }
        if (!loaded.isEmpty()) {
            log.info("custom factors loaded into registry: {}", loaded.size());
        }
    }

    // ── 查询 ─────────────────────────────────────────────────────────────

    /** 该用户目录（目录合并由控制器拼装；此处给注册表同步后的 spec 视图）。 */
    public List<CustomFactorRecord> list(long userId) {
        return repository.list(userId).stream().map(CustomFactorExe::toRecord).toList();
    }

    // ── 创建（custom / composite 同入口，kind 区分） ─────────────────────

    @Transactional
    public CustomFactorRecord create(long userId, boolean composite, String requestedId,
                                     String label, String group, String formula,
                                     Map<String, Double> members, String description,
                                     String direction) {
        String prefix = composite ? "cf" : "uf";
        String factorId = CustomFactorSpecs.resolveId(requestedId, label, prefix);
        CustomFactorSpecs.requireValidUserFacingId(factorId, composite);
        int version = repository.find(userId, factorId)
                .map(CustomFactorRepository.CustomFactorRow::version)
                .map(v -> v + 1)
                .orElse(1);
        Map<String, Double> normalizedMembers = composite ? normalizeMembers(members, userId) : null;
        // composite 持久化 formula = 渲染文本（store.py formula_text 同形，非空约束）
        String formulaText = composite
                ? CustomFactorSpecs.compositeExpression(normalizedMembers)
                : formula;
        CustomFactorRecord record = new CustomFactorRecord(0, userId,
                composite ? "composite" : "custom", factorId, label,
                defaultGroup(group, composite), formulaText,
                normalizedMembers, description == null ? "" : description,
                direction == null ? "none" : direction, FactorLifecycle.DRAFT, version,
                Instant.now(), Instant.now());
        register(record);
        persist(record);
        return record;
    }

    /** 展示分组缺省（store.py：custom=「自定义」、composite=「组合」；落库前定死）。 */
    private static String defaultGroup(String group, boolean composite) {
        if (group != null && !group.isBlank()) {
            return group;
        }
        return composite ? "组合" : "自定义";
    }

    /** 编辑（api/factors.py update_custom_factor）：公式变化回 draft；版本提升重注册。 */
    @Transactional
    public CustomFactorRecord update(long userId, String factorId, String label, String group,
                                     String formula, String description, String direction) {
        CustomFactorRepository.CustomFactorRow target = repository.find(userId, factorId)
                .orElseThrow(() -> new CustomFactorException(404, "自定义因子不存在: " + factorId));
        if (!"custom".equals(target.kind())) {
            throw new CustomFactorException(400, "仅自定义因子支持公式编辑 (kind=" + target.kind() + ")");
        }
        boolean formulaChanged = target.formula() == null || !target.formula().equals(formula);
        String status = formulaChanged ? FactorLifecycle.DRAFT : target.status();
        int version = target.version() + 1;
        CustomFactorRecord record = new CustomFactorRecord(target.id(), userId, target.kind(),
                factorId, label, defaultGroup(group, false), formula, null,
                description == null ? "" : description, direction == null ? "none" : direction,
                status, version, target.createdAt(), Instant.now());
        register(record);
        persist(record);
        return record;
    }

    /**
     * 删除（delete_custom_factor）：引用检查 fail-closed（被引用拒删，force 可越）；
     * 注册表运行位注销 + 行删除。
     *
     * @return 被删除的运行期 id 与引用清单（响应体用）
     */
    @Transactional
    public DeleteResult delete(long userId, String factorId, boolean force) {
        String registryId = CustomFactorSpecs.registryId(userId, factorId);
        boolean exists = registry.get(registryId) != null;
        boolean rowExists = repository.find(userId, factorId).isPresent();
        if (!exists && !rowExists) {
            throw new CustomFactorException(404, "因子不存在: " + factorId);
        }
        // 词元级引用匹配（LIKE 前缀子串会误报 u1_uf_mom × u1_uf_mom_x）
        java.util.regex.Pattern token =
                java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(registryId)
                        + "(?![A-Za-z0-9_])");
        List<String> references = new ArrayList<>();
        for (CustomFactorRepository.CustomFactorRow row : repository.listAll()) {
            if (row.userId() == userId && row.factorId().equals(factorId)) {
                continue;
            }
            String haystack = (row.formula() == null ? "" : row.formula())
                    + "\n" + (row.membersJson() == null ? "" : row.membersJson());
            if (token.matcher(haystack).find()) {
                references.add("custom_factors/" + row.factorId());
            }
        }
        if (!references.isEmpty() && !force) {
            throw new CustomFactorException(409,
                    "该因子仍有引用, 拒绝删除 (可带 force=true 强制)", references);
        }
        if (exists) {
            registry.unregister(registryId);
        }
        repository.delete(userId, factorId);
        return new DeleteResult(registryId, references);
    }

    public record DeleteResult(String registryId, List<String> references) {
    }

    /** 状态迁移（update_factor_status + 工单合法迁移矩阵 fail-closed）。 */
    @Transactional
    public CustomFactorRecord updateStatus(long userId, String factorId, String status) {
        if (!FactorLifecycle.isValidStatus(status)) {
            throw new CustomFactorException(400,
                    "status 必须是 " + new TreeSet<>(FactorLifecycle.STATUSES) + " 之一");
        }
        CustomFactorRepository.CustomFactorRow target = repository.find(userId, factorId)
                .orElseThrow(() -> new CustomFactorException(404, "自定义因子不存在: " + factorId));
        try {
            FactorLifecycle.requireTransition(target.status(), status);
        } catch (IllegalArgumentException e) {
            throw new CustomFactorException(400, String.valueOf(e.getMessage()));
        }
        CustomFactorRecord record = new CustomFactorRecord(target.id(), userId, target.kind(),
                factorId, target.label(), target.group(), target.formula(),
                parseMembers(target.membersJson()), target.description(), target.direction(),
                status, target.version(), target.createdAt(), Instant.now());
        reregisterWithMetadataChange(record);
        persist(record);
        return record;
    }

    /** 分组变更（update_factor_group）：元数据变更，版本不提升。 */
    @Transactional
    public CustomFactorRecord updateGroup(long userId, String factorId, String group) {
        String trimmed = group == null ? "" : group.strip();
        if (trimmed.isEmpty()) {
            throw new CustomFactorException(400, "分组名不能为空");
        }
        if (trimmed.length() > 24) {
            throw new CustomFactorException(400, "分组名过长: > 24");
        }
        CustomFactorRepository.CustomFactorRow target = repository.find(userId, factorId)
                .orElseThrow(() -> new CustomFactorException(404, "自定义因子不存在: " + factorId));
        CustomFactorRecord record = new CustomFactorRecord(target.id(), userId, target.kind(),
                factorId, target.label(), trimmed, target.formula(),
                parseMembers(target.membersJson()), target.description(), target.direction(),
                target.status(), target.version(), target.createdAt(), Instant.now());
        reregisterWithMetadataChange(record);
        persist(record);
        return record;
    }

    /**
     * 归档/恢复（TSP v0.3.35 {@code _set_factor_archived} 逐条语义）：可逆标记位，
     * 只影响因子库/选择器可见性——<b>不注销注册表、不触碰 status/version</b>，已引用
     * 该因子的策略/信号/评分列照常计算（fail-closed 的优雅降级口径）。未知因子 404。
     */
    @Transactional
    public CustomFactorRecord setArchived(long userId, String factorId, boolean archived) {
        CustomFactorRepository.CustomFactorRow target = repository.find(userId, factorId)
                .orElseThrow(() -> new CustomFactorException(404, "自定义因子不存在: " + factorId));
        repository.setArchived(userId, factorId, archived);
        return toRecord(repository.find(userId, factorId).orElse(target));
    }

    // ── 内部 ─────────────────────────────────────────────────────────────

    /** 校验并注册（版本门禁由 registry.register fail-closed）。 */
    private void register(CustomFactorRecord record) {
        registry.register(CustomFactorSpecs.toSpec(record, registry));
    }

    /** 元数据变更（状态/分组）：先注销再注册——版本不提升的直接 register 会被拒。 */
    private void reregisterWithMetadataChange(CustomFactorRecord record) {
        String registryId = CustomFactorSpecs.registryId(record.userId(), record.factorId());
        if (registry.get(registryId) != null) {
            registry.unregister(registryId);
        }
        try {
            registry.register(CustomFactorSpecs.toSpec(record, registry));
        } catch (RuntimeException e) {
            throw new CustomFactorException(400, String.valueOf(e.getMessage()));
        }
    }

    /** 存储行 ← record（members 序列化 composite 权重表）。 */
    private void persist(CustomFactorRecord record) {
        String membersJson;
        try {
            membersJson = record.members() == null ? null
                    : JSON.writeValueAsString(record.members());
        } catch (Exception e) {
            throw new CustomFactorException(400, "成员权重序列化失败: " + e.getMessage());
        }
        repository.upsert(record.userId(), record.kind(), record.factorId(), record.label(),
                record.group(), record.formula(), membersJson, record.description(),
                record.direction(), record.status(), record.version());
    }

    /** 行 → record（lang 存储层无列，恒 null——python 判定在 toSpec 编译面）。 */
    private static CustomFactorRecord toRecord(CustomFactorRepository.CustomFactorRow row) {
        return new CustomFactorRecord(row.id(), row.userId(), row.kind(), row.factorId(),
                row.label(), row.group(), row.formula(), parseMembers(row.membersJson()),
                row.description(), row.direction(), row.status(), row.version(), null,
                row.archived(), row.archivedAt(), row.createdAt(), row.updatedAt());
    }

    /** 行 → spec（启动装载路径；解析失败抛异常由调用方告警跳过）。 */
    private FactorSpec toSpec(CustomFactorRepository.CustomFactorRow row) {
        return CustomFactorSpecs.toSpec(toRecord(row), registry);
    }

    /** 创建入口的成员归一化（用户面 slug → 运行期 id；校验交给 toSpec 统一 fail）。 */
    private static Map<String, Double> normalizeMembers(Map<String, Double> members, long userId) {
        if (members == null) {
            return null;
        }
        Map<String, Double> normalized = new LinkedHashMap<>();
        members.forEach((k, v) -> {
            String key = CustomFactorSpecs.CUSTOM_ID_PATTERN.matcher(k).matches()
                    || CustomFactorSpecs.COMPOSITE_ID_PATTERN.matcher(k).matches()
                    ? CustomFactorSpecs.registryId(userId, k) : k;
            normalized.put(key, v);
        });
        return normalized;
    }

    /** members jsonb → map（损坏 payload 按缺省 null 处理——启动面不炸）。 */
    private static Map<String, Double> parseMembers(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(json, MEMBERS_TYPE);
        } catch (Exception e) {
            return null;
        }
    }

    /** 编译面暴露（控制器 validate 联动自定义目录后的语义校验用）。 */
    public Optional<CompiledFormula> compile(String formula) {
        return Optional.of(FactorDsl.compile(formula, registry));
    }
}
