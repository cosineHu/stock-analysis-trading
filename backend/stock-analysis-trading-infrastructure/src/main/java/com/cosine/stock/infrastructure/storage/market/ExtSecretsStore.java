package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 扩展数据拉取凭据库（上游 app/secrets_store.py 对偶）：{@code {data.dir}/
 * user_data/secrets.json} 单文件（进程内锁 + 原子写）。Key 只存这里不落
 * config.json——config.json 会进导出/备份链，凭据随配置导出是泄漏面。
 *
 * <p>环境变量兜底（上游 get_env_backed_secret 同口径）：字段缺失时回读
 * 环境变量 {@code FIELD_NAME 大写}（如 {@code ext_gn_ths_api_key} →
 * {@code EXT_GN_THS_API_KEY}）——容器部署凭据可走 env 注入不落盘。
 */
@Component
public class ExtSecretsStore {

    private static final Logger log = LoggerFactory.getLogger(ExtSecretsStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;
    private final Object lock = new Object();

    public ExtSecretsStore(DataProperties dataProperties) {
        this.file = Path.of(dataProperties.getDir(), "user_data", "secrets.json");
    }

    /** 扩展数据拉取 Key 的字段名（上游 ext_api_key_field 同式）。 */
    public static String extApiKeyField(String configId) {
        return "ext_" + configId + "_api_key";
    }

    /** 取密钥（env 兜底：字段名大写）；缺失返回 null。 */
    public String getEnvBacked(String field) {
        String value = get(field);
        if (value != null && !value.isBlank()) {
            return value;
        }
        String env = System.getenv(field.toUpperCase());
        return env == null || env.isBlank() ? null : env;
    }

    /** 取密钥明文（仅服务端注入出站请求用，不落日志/响应）。 */
    public String get(String field) {
        synchronized (lock) {
            try {
                if (!Files.isRegularFile(file)) {
                    return null;
                }
                JsonNode node = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
                JsonNode value = node.get(field);
                return value == null || value.isNull() ? null : value.asText();
            } catch (IOException e) {
                log.warn("secrets read failed: {}", e.toString());
                return null;
            }
        }
    }

    /** 批量保存（merge 写）。 */
    public void save(Map<String, String> updates) {
        synchronized (lock) {
            Map<String, Object> doc = readAll();
            doc.putAll(updates);
            write(doc);
        }
    }

    /** 清除字段（幂等）。 */
    public void clear(String... fields) {
        synchronized (lock) {
            Map<String, Object> doc = readAll();
            for (String field : fields) {
                doc.remove(field);
            }
            write(doc);
        }
    }

    /** 脱敏展示（上游 mask 同式：前 4 + **** + 后 4；过短全掩）。 */
    public static String mask(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        if (key.length() <= 8) {
            return "*".repeat(key.length());
        }
        return key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }

    private Map<String, Object> readAll() {
        try {
            if (Files.isRegularFile(file)) {
                JsonNode node = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
                Map<String, Object> out = new LinkedHashMap<>();
                node.properties().forEach(e -> out.put(e.getKey(),
                        e.getValue().isNull() ? null : e.getValue().asText()));
                return out;
            }
        } catch (IOException e) {
            log.warn("secrets parse failed, starting fresh: {}", e.toString());
        }
        return new LinkedHashMap<>();
    }

    private void write(Map<String, Object> doc) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), ".secrets", ".tmp");
            Files.writeString(tmp, JSON.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(doc), StandardCharsets.UTF_8);
            try {
                // POSIX 0600（上游同款；Windows/非 POSIX 文件系统静默跳过）
                Files.setPosixFilePermissions(tmp,
                        PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | IOException ignored) {
                // 非 POSIX 文件系统：保持默认权限（文档化偏差）
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("secrets write failed", e);
        }
    }

    /** 单字段便捷读（Optional 语义）。 */
    public Optional<String> find(String field) {
        return Optional.ofNullable(get(field));
    }
}
