package com.cosine.stock.app.screener;

import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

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
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * composite 组合策略持久化（JSON 面）：{@code {data.dir}/user_data/strategies/
 * composite/{id}.json} 每组合一档——上游落 {@code data_dir/strategies/composite/
 * guardian_combo_*.py} 源文件，本仓不执行 Python，组合以 JSON 定义落档、执行语义
 * 在 domain {@code CompositeMerge}（回测/选股同一口径，CONTRIBUTING §5.1 同构）。
 *
 * <p>守护组合生成上限 {@value #MAX_COMBOS}=50（上游 _GUARDIAN_COMBO_MAX，防无限
 * 膨胀）；id 安全校验与原子写同 {@link com.cosine.stock.app.guardian.GuardianProfileStore}
 * 纪律（temp+move + 进程内锁）。
 */
@Component
public class CompositeStrategyStore {

    private static final Logger log = LoggerFactory.getLogger(CompositeStrategyStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int SCHEMA_VERSION = 1;
    /** 累计组合上限（上游 _GUARDIAN_COMBO_MAX）。 */
    public static final int MAX_COMBOS = 50;
    static final Pattern COMBO_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$");

    private final Path root;
    private final ReentrantLock lock = new ReentrantLock();

    public CompositeStrategyStore(DataProperties dataProperties) {
        this.root = Path.of(dataProperties.getDir(), "user_data", "strategies", "composite");
    }

    // ── 读写 ──

    public Optional<CompositeStrategy> find(String id) {
        requireValidId(id);
        lock.lock();
        try {
            return readCombo(id);
        } finally {
            lock.unlock();
        }
    }

    /** 全量组合（id 升序；损坏档跳过并告警——单档缺陷不放大为目录不可用）。 */
    public List<CompositeStrategy> list() {
        lock.lock();
        try {
            if (!Files.isDirectory(root)) {
                return List.of();
            }
            List<CompositeStrategy> out = new ArrayList<>();
            try (var files = Files.newDirectoryStream(root, "*.json")) {
                for (Path file : files) {
                    String id = file.getFileName().toString().replace(".json", "");
                    readCombo(id).ifPresent(out::add);
                }
            } catch (IOException e) {
                log.warn("composite strategy list failed: {}", e.toString());
                return List.of();
            }
            out.sort(Comparator.comparing(CompositeStrategy::id));
            return List.copyOf(out);
        } finally {
            lock.unlock();
        }
    }

    public int count() {
        return list().size();
    }

    /** 落档（原子写；调用方保证幂等/上限语义——create 入口先查重再写）。 */
    public CompositeStrategy save(CompositeStrategy combo) {
        requireValidId(combo.id());
        lock.lock();
        try {
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("schema_version", SCHEMA_VERSION);
            doc.put("id", combo.id());
            doc.put("name", combo.name());
            doc.put("description", combo.description());
            doc.put("max_hold_days", combo.maxHoldDays());
            List<Map<String, Object>> children = new ArrayList<>();
            for (CompositeStrategy.Child child : combo.children()) {
                children.add(new LinkedHashMap<>(Map.of(
                        "strategy_id", child.strategyId(),
                        "weight", child.weight())));
            }
            doc.put("children", children);
            doc.put("source", "composite");
            doc.put("created_at", Instant.now().toString());
            try {
                Files.createDirectories(root);
                Path target = root.resolve(combo.id() + ".json");
                Path temp = Files.createTempFile(root, "." + combo.id(), ".tmp");
                Files.writeString(temp, JSON.writeValueAsString(doc), StandardCharsets.UTF_8);
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw new IllegalStateException("composite strategy save failed", e);
            }
            return combo;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 删除组合档（checkpoint §二十四，撤 §十二「组合无删除端点」诚实边界）：
     * 原子移除；文件缺席 → false（幂等删除不抛——上游 unlink missing_ok 同语义）。
     * 依赖引用检查由调用方做（本类只管档面）。
     */
    public boolean delete(String id) {
        requireValidId(id);
        lock.lock();
        try {
            Path target = root.resolve(id + ".json");
            if (!Files.isRegularFile(target)) {
                return false;
            }
            try {
                Files.deleteIfExists(target);
                return true;
            } catch (IOException e) {
                throw new IllegalStateException("composite strategy delete failed: " + id, e);
            }
        } finally {
            lock.unlock();
        }
    }

    // ── 内部 ──

    private Optional<CompositeStrategy> readCombo(String id) {
        Path file = root.resolve(id + ".json");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            JsonNode node = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
            if (node.get("schema_version").asInt() != SCHEMA_VERSION || !node.has("children")) {
                log.warn("composite strategy {} schema mismatch, skipped", id);
                return Optional.empty();
            }
            List<CompositeStrategy.Child> children = new ArrayList<>();
            for (JsonNode child : node.get("children")) {
                children.add(new CompositeStrategy.Child(
                        child.get("strategy_id").asText(),
                        child.get("weight").asDouble()));
            }
            JsonNode maxHold = node.get("max_hold_days");
            return Optional.of(new CompositeStrategy(
                    node.get("id").asText(),
                    node.get("name").asText(""),
                    node.get("description").asText(""),
                    children,
                    maxHold == null || maxHold.isNull() ? null : maxHold.asInt()));
        } catch (IOException | RuntimeException e) {
            log.warn("composite strategy {} unreadable, skipped: {}", id, e.toString());
            return Optional.empty();
        }
    }

    private void requireValidId(String id) {
        if (id == null || !COMBO_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("invalid composite strategy id: " + id);
        }
    }
}
