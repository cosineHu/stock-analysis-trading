package com.cosine.stock.app.guardian;

import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 守护策略档案持久化（JSON 面，对偶上游 services/guardian_store.py）：
 * {@code {data.dir}/user_data/strategy_guardian/{strategy_id}.json} 每策略
 * 一档 + {@code combinations.json} 组合建议。判定/复验语义的落档载体——
 * schema 与状态机逐字段对偶上游（引用行号见各方法 javadoc）：
 *
 * <ul>
 *   <li>状态机 {@code pending → healthy/watch → retired}（GUARDIAN_STATUSES，
 *       上游 backtest/guardian.py:18-20）；retired 不自动复验——重新守护 =
 *       drop 后重新入护；</li>
 *   <li>status 仅在<b>变化时</b>刷 {@code status_since}，updated_at 每写必刷
 *       （guardian_store.py:192-200）；</li>
 *   <li>checks 滚动保留最近 52 条（MAX_CHECKS，backtest/guardian.py:28）；</li>
 *   <li>create_baseline 幂等：档案已存在直接返回现有——「重复发布不覆盖历史」
 *       （guardian_store.py:116-125）；</li>
 *   <li>set_baseline_metrics 仅允许 trailing_reference（首跑标定回填，
 *       :204-223，落 calibrated_at）；</li>
 *   <li>strategy_id 安全校验 + resolve 后必须在根内（fail-closed 路径逃逸，
 *       :242-249）；drop 只删本目录档案不碰策略源码；</li>
 *   <li>原子写 temp+move（IntegrityScanExe 同款）+ 进程内锁串行化。</li>
 * </ul>
 *
 * <p>多实例部署的锁语义不在本部署范围（单进程托管，spec 关键决定 11）。
 *
 * <p><b>归属语义（M107）</b>：本池是<b>全局单份</b>——键是策略 id，而策略目录
 * （内建/composite/mined_ 发布件）全局共享，故同一策略只能有一份档案。谁可改
 * 由 {@link GuardianAdminGate} 在 API 边界收口（写面 ADMIN，读面登录即可），
 * <b>不在本类内做权限判定</b>：store 也被调度器与挖掘发布旁路调用，那些路径
 * 没有请求上下文，把角色判断放进 store 会让两条内部链路凭空失败。
 */
@Component
public class GuardianProfileStore {

    private static final Logger log = LoggerFactory.getLogger(GuardianProfileStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 上游 backtest/guardian.py:28 MAX_CHECKS。 */
    static final int MAX_CHECKS = 52;
    static final Set<String> STATUSES = Set.of("pending", "healthy", "watch", "retired");
    static final Set<String> BASELINE_KINDS = Set.of("mining_gate", "trailing_reference");
    static final Pattern STRATEGY_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$");
    static final String COMBINATIONS_FILE = "combinations.json";
    static final int MAX_SUGGESTIONS = 10;

    private final Path root;
    private final ReentrantLock lock = new ReentrantLock();

    public GuardianProfileStore(DataProperties dataProperties) {
        this.root = Path.of(dataProperties.getDir(), "user_data", "strategy_guardian");
    }

    // ── 档案读写 ──

    /**
     * 入护（幂等）：档案已存在直接返回现有（「重复发布不覆盖历史」，
     * guardian_store.py:116-125）；新档案 {@code status=pending} +
     * baseline（kind ∈ BASELINE_KINDS，data_as_of 须 ISO 日期，:318-324）。
     */
    public Map<String, Object> createBaseline(String strategyId, String kind,
                                              String objective, String dataAsOf,
                                              Map<String, Object> metrics,
                                              Map<String, Object> provenance) {
        requireValidId(strategyId);
        if (!BASELINE_KINDS.contains(kind)) {
            throw new IllegalArgumentException("未知基线类型: " + kind);
        }
        Instant now = Instant.now();
        lock.lock();
        try {
            Optional<Map<String, Object>> existing = readProfile(strategyId);
            if (existing.isPresent()) {
                return existing.get();
            }
            Map<String, Object> baseline = new LinkedHashMap<>();
            baseline.put("kind", kind);
            baseline.put("data_as_of", dataAsOf);
            baseline.put("objective", objective);
            baseline.put("metrics", metrics == null ? Map.of() : metrics);
            baseline.put("provenance", provenance == null ? Map.of() : provenance);
            baseline.put("created_at", now.toString());
            Map<String, Object> profile = new LinkedHashMap<>();
            profile.put("schema_version", 1);
            profile.put("strategy_id", strategyId);
            profile.put("baseline", baseline);
            profile.put("status", "pending");
            profile.put("status_reason", null);
            profile.put("status_since", now.toString());
            profile.put("checks", new ArrayList<>());
            profile.put("created_at", now.toString());
            profile.put("updated_at", now.toString());
            writeProfile(profile);
            return profile;
        } finally {
            lock.unlock();
        }
    }

    public Optional<Map<String, Object>> find(String strategyId) {
        requireValidId(strategyId);
        lock.lock();
        try {
            return readProfile(strategyId);
        } finally {
            lock.unlock();
        }
    }

    /** 全量档案，按 updated_at 升序（上游 list_profiles :154-169）；损坏跳过告警。 */
    public List<Map<String, Object>> listProfiles() {
        lock.lock();
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            if (!Files.isDirectory(root)) {
                return out;
            }
            try (var stream = Files.list(root)) {
                for (Path p : stream.filter(f -> f.getFileName().toString().endsWith(".json"))
                        .filter(f -> !COMBINATIONS_FILE.equals(f.getFileName().toString()))
                        .toList()) {
                    try {
                        Map<String, Object> value = JSON.readValue(Files.readString(p, StandardCharsets.UTF_8),
                                new TypeReference<Map<String, Object>>() { });
                        if (!STATUSES.contains(String.valueOf(value.get("status")))) {
                            log.warn("guardian profile has invalid status, skipped: {}",
                                    p.getFileName());
                            continue;
                        }
                        out.add(value);
                    } catch (Exception e) {
                        log.warn("guardian profile unreadable, skipped: {}",
                                SafeEcho.sanitize(e.toString()));
                    }
                }
            } catch (IOException e) {
                log.warn("guardian profile dir scan failed: {}",
                        SafeEcho.sanitize(e.toString()));
            }
            out.sort(Comparator.comparing(m -> String.valueOf(m.get("updated_at"))));
            return out;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 状态转移：非法状态抛错（:192-193）；status 仅变化时刷 status_since
     * （:196-199）；updated_at 每次刷（:200）。
     */
    public void setStatus(String strategyId, String status, String reason) {
        if (!STATUSES.contains(status)) {
            throw new IllegalArgumentException("未知守护状态: " + status);
        }
        lock.lock();
        try {
            Map<String, Object> profile = readProfile(strategyId)
                    .orElseThrow(() -> new IllegalArgumentException("守护档案不存在: " + strategyId));
            String previous = String.valueOf(profile.get("status"));
            profile.put("status", status);
            if (!previous.equals(status)) {
                profile.put("status_since", Instant.now().toString());
            }
            profile.put("status_reason", reason);
            profile.put("updated_at", Instant.now().toString());
            writeProfile(profile);
        } finally {
            lock.unlock();
        }
    }

    /** check 追加 + 滚动保留最近 MAX_CHECKS 条（:173-183）；每条必带 checked_at。 */
    @SuppressWarnings("unchecked")
    public void appendCheck(String strategyId, Map<String, Object> check) {
        lock.lock();
        try {
            Map<String, Object> profile = readProfile(strategyId)
                    .orElseThrow(() -> new IllegalArgumentException("守护档案不存在: " + strategyId));
            List<Object> checks = (List<Object>) profile.getOrDefault("checks", new ArrayList<>());
            List<Object> rolled = new ArrayList<>(checks);
            rolled.add(check);
            while (rolled.size() > MAX_CHECKS) {
                rolled.remove(0);
            }
            profile.put("checks", rolled);
            profile.put("updated_at", Instant.now().toString());
            writeProfile(profile);
        } finally {
            lock.unlock();
        }
    }

    /**
     * trailing_reference 首跑标定回填（:204-223）：仅该 kind 可写 metrics，
     * 落 calibrated_at；mining_gate 基线 metrics 在 create 时已带，不可改写。
     */
    @SuppressWarnings("unchecked")
    public void setBaselineMetrics(String strategyId, Map<String, Object> metrics) {
        lock.lock();
        try {
            Map<String, Object> profile = readProfile(strategyId)
                    .orElseThrow(() -> new IllegalArgumentException("守护档案不存在: " + strategyId));
            Map<String, Object> baseline = (Map<String, Object>) profile.get("baseline");
            if (baseline == null || !"trailing_reference".equals(baseline.get("kind"))) {
                throw new IllegalArgumentException("仅 trailing_reference 基线可标定回填");
            }
            Map<String, Object> merged = new LinkedHashMap<>(baseline.get("metrics") == null
                    ? Map.of() : (Map<String, Object>) baseline.get("metrics"));
            merged.putAll(metrics);
            merged.put("calibrated_at", Instant.now().toString());
            baseline.put("metrics", merged);
            profile.put("updated_at", Instant.now().toString());
            writeProfile(profile);
        } finally {
            lock.unlock();
        }
    }

    /** drop：只删本目录档案，不碰策略源码（:225-232）。 */
    public boolean drop(String strategyId) {
        requireValidId(strategyId);
        lock.lock();
        try {
            Path path = profilePath(strategyId);
            try {
                if (!path.normalize().startsWith(root.normalize())) {
                    throw new IllegalStateException("档案路径逃逸: " + strategyId);
                }
                return Files.deleteIfExists(path);
            } catch (IOException e) {
                throw new IllegalStateException("守护档案删除失败: " + strategyId, e);
            }
        } finally {
            lock.unlock();
        }
    }

    // ── 组合建议文件 ──

    /** combinations.json 读取：缺失/损坏/非 dict → null（上游 :48-56）。 */
    public Map<String, Object> readCombinations() {
        lock.lock();
        try {
            Path path = root.resolve(COMBINATIONS_FILE);
            if (!Files.isRegularFile(path)) {
                return null;
            }
            try {
                Map<String, Object> value = JSON.readValue(Files.readString(path, StandardCharsets.UTF_8),
                        new TypeReference<Map<String, Object>>() { });
                return Integer.valueOf(1).equals(value.get("schema_version")) ? value : null;
            } catch (Exception e) {
                log.info("guardian combinations unreadable, treated as none: {}",
                        SafeEcho.sanitize(e.toString()));
                return null;
            }
        } finally {
            lock.unlock();
        }
    }

    /** 组合建议落盘：suggestions 截 10 条（上游 :39）；原子写。 */
    public void writeCombinations(Map<String, Object> document) {
        lock.lock();
        try {
            Object suggestions = document.get("suggestions");
            if (suggestions instanceof List<?> list && list.size() > MAX_SUGGESTIONS) {
                document.put("suggestions", list.subList(0, MAX_SUGGESTIONS));
            }
            Files.createDirectories(root);
            atomicWrite(root.resolve(COMBINATIONS_FILE), document);
        } catch (IOException e) {
            throw new IllegalStateException("组合建议落盘失败", e);
        } finally {
            lock.unlock();
        }
    }

    // ── 内部 ──

    private Optional<Map<String, Object>> readProfile(String strategyId) {
        Path path = profilePath(strategyId);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        try {
            Map<String, Object> value = JSON.readValue(Files.readString(path, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            String status = String.valueOf(value.get("status"));
            if (!STATUSES.contains(status)) {
                log.warn("guardian profile has invalid status, ignored: {} {}", strategyId, status);
                return Optional.empty();
            }
            return Optional.of(value);
        } catch (Exception e) {
            log.warn("guardian profile unreadable: {} {}",
                    strategyId, SafeEcho.sanitize(e.toString()));
            return Optional.empty();
        }
    }

    private void writeProfile(Map<String, Object> profile) {
        try {
            Files.createDirectories(root);
            atomicWrite(profilePath(String.valueOf(profile.get("strategy_id"))), profile);
        } catch (IOException e) {
            throw new IllegalStateException("守护档案落盘失败", e);
        }
    }

    /** 原子写（temp + ATOMIC_MOVE；同分区 move 保证原子，异常回退 REPLACE_EXISTING）。 */
    private void atomicWrite(Path path, Map<String, Object> value) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(tmp, JSON.writeValueAsString(value), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private Path profilePath(String strategyId) {
        requireValidId(strategyId);
        Path path = root.resolve(strategyId + ".json").normalize();
        // fail-closed 路径逃逸检查（上游 :248-249 同语义）
        if (!path.startsWith(root.normalize())) {
            throw new IllegalArgumentException("策略 id 越界: " + strategyId);
        }
        return path;
    }

    private static void requireValidId(String strategyId) {
        if (strategyId == null || !STRATEGY_ID.matcher(strategyId).matches()) {
            throw new IllegalArgumentException("非法策略 id: " + strategyId);
        }
    }
}
