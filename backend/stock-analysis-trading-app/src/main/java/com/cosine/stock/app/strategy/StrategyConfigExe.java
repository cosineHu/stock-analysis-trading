package com.cosine.stock.app.strategy;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 策略配置持久化（checkpoint §二十七，上游 app/strategy/config.py 直移适配）：
 * 用户对策略的定制设置（名称/描述/基础过滤/参数/展示上限等）按用户隔离落 JSON，
 * 保存/重置/回读 + 运行链合并读。存储
 * {@code {data.dir}/user_data/strategy_overrides/{userId}/{strategyId}.json}
 * （上游单用户桌面形态无 user 维度——本仓多用户惯例对齐 custom_signals/
 * monitor_rules 的按 userId 目录隔离）。契约语义逐条对齐上游：
 * <ul>
 *   <li><b>save = 全量覆盖写</b>（上游 save_override 同语义——vendored
 *       Settings 对话框提交的就是全形状载荷）；</li>
 *   <li><b>patch = 读-改-写</b>（上游 patch_config 同语义：只动提交键，
 *       其余保留）；</li>
 *   <li><b>delete 幂等</b>（上游 delete_override：文件缺席不报错）；</li>
 *   <li><b>load fail-open</b>（上游 load_override：损坏/缺失返回空 Map——
 *       覆盖配置缺陷不放大为运行不可用）；</li>
 *   <li><b>normalize</b>（上游 normalize_override 直移）：basic_filter 清
 *       null 值键（空对象整个移除）。</li>
 * </ul>
 * 本类只管档面；策略存在性校验与运行链合并由调用方/消费方做。
 */
@Component
public class StrategyConfigExe {

    private static final Logger log = LoggerFactory.getLogger(StrategyConfigExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path baseDir;

    public StrategyConfigExe(@Value("${app.data.dir}") String dataDir) {
        this.baseDir = Paths.get(dataDir, "user_data", "strategy_overrides");
    }

    /** 全量覆盖写（上游 save_override；原子写 + basic_filter 归一）。 */
    public void save(long userId, String strategyId, Map<String, Object> overrides) {
        write(userId, strategyId, normalize(overrides == null ? Map.of() : overrides));
    }

    /** 读-改-写（上游 patch_config：只动提交键）。 */
    public void patch(long userId, String strategyId, Map<String, Object> overrides) {
        Map<String, Object> merged = new LinkedHashMap<>(load(userId, strategyId));
        if (overrides != null) {
            merged.putAll(overrides);
        }
        write(userId, strategyId, normalize(merged));
    }

    /** 覆盖重置（幂等；文件缺席即已是默认态）。 */
    public void delete(long userId, String strategyId) {
        try {
            Files.deleteIfExists(file(userId, strategyId));
        } catch (IOException e) {
            throw new IllegalStateException(
                    "strategy override delete failed: " + strategyId + ": " + e.getMessage(), e);
        }
    }

    /** 读取覆盖配置（缺省/损坏 → 空 Map，上游 load_override fail-open 同语义）。 */
    public Map<String, Object> load(long userId, String strategyId) {
        Path file = file(userId, strategyId);
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        try {
            Map<String, Object> raw = JSON.readValue(file.toFile(), Map.class);
            return normalize(raw);
        } catch (IOException | RuntimeException e) {
            log.warn("strategy override {} load failed: {}", strategyId, e.toString());
            return Map.of();
        }
    }

    /** 全量覆盖配置（{strategyId: overrides}，id 升序——目录投影批量消费）。 */
    public Map<String, Map<String, Object>> loadAll(long userId) {
        Path dir = baseDir.resolve(String.valueOf(userId));
        if (!Files.isDirectory(dir)) {
            return Map.of();
        }
        Map<String, Map<String, Object>> out = new TreeMap<>();
        try (var files = Files.newDirectoryStream(dir, "*.json")) {
            for (Path file : files) {
                String id = file.getFileName().toString().replace(".json", "");
                Map<String, Object> overrides = load(userId, id);
                if (!overrides.isEmpty()) {
                    out.put(id, overrides);
                }
            }
        } catch (IOException e) {
            log.warn("strategy overrides list failed: {}", e.toString());
            return Map.of();
        }
        return Map.copyOf(out);
    }

    // ── 内部 ─────────────────────────────────────────────────────────

    private Path file(long userId, String strategyId) {
        return baseDir.resolve(String.valueOf(userId)).resolve(strategyId + ".json");
    }

    private void write(long userId, String strategyId, Map<String, Object> overrides) {
        Path file = file(userId, strategyId);
        try {
            Files.createDirectories(file.getParent());
            Path temp = Files.createTempFile(file.getParent(), "." + strategyId, ".tmp");
            Files.writeString(temp, JSON.writeValueAsString(overrides), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "strategy override save failed: " + strategyId + ": " + e.getMessage(), e);
        }
    }

    /** 上游 normalize_override 直移：basic_filter 清 null 值键（空对象整个移除）。 */
    private static Map<String, Object> normalize(Map<String, Object> data) {
        Map<String, Object> out = new LinkedHashMap<>(data);
        Object basicFilter = out.get("basic_filter");
        if (basicFilter instanceof Map<?, ?> bf) {
            Map<String, Object> cleaned = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : bf.entrySet()) {
                if (entry.getValue() != null) {
                    cleaned.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            if (cleaned.isEmpty()) {
                out.remove("basic_filter");
            } else {
                out.put("basic_filter", cleaned);
            }
        }
        return out;
    }
}
