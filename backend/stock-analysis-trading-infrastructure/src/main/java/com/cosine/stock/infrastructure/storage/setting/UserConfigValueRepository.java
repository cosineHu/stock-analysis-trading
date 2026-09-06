package com.cosine.stock.infrastructure.storage.setting;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/**
 * user_config_values 访问（复合主键 (user_id, config_key) 不适配 Spring Data @Id 模型，
 * 用 JdbcTemplate 的 upsert/查询实现）。user_id = 0 为 SYSTEM 全局层（约定）。
 */
@Repository
public class UserConfigValueRepository {

    /** SYSTEM 全局层的 user_id 约定值 */
    public static final long SYSTEM_USER_ID = 0L;

    private final JdbcTemplate jdbc;

    public UserConfigValueRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<String> findValue(long userId, String configKey) {
        return jdbc.query(
                        "SELECT value FROM user_config_values WHERE user_id = ? AND config_key = ?",
                        (rs, i) -> rs.getString(1), userId, configKey)
                .stream().findFirst()
                .map(UserConfigValueRepository::stripJsonQuotes);   // jsonb 字符串形态读回带引号
    }

    private static String stripJsonQuotes(String raw) {
        if (raw == null || raw.length() < 2) {
            return raw;
        }
        return (raw.startsWith("\"") && raw.endsWith("\""))
                ? raw.substring(1, raw.length() - 1) : raw;
    }

    public void upsert(long userId, String configKey, String rawValue) {
        jdbc.update("""
                INSERT INTO user_config_values (user_id, config_key, value, updated_at)
                VALUES (?, ?, to_jsonb(?::text), now())
                ON CONFLICT (user_id, config_key)
                DO UPDATE SET value = to_jsonb(EXCLUDED.value::text), updated_at = now()
                """, userId, configKey, rawValue);
    }

    public void delete(long userId, String configKey) {
        jdbc.update("DELETE FROM user_config_values WHERE user_id = ? AND config_key = ?",
                userId, configKey);
    }
}
