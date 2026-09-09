package com.cosine.stock.infrastructure.storage.setting;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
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

    /**
     * jsonb 字符串形态读回修复：写入侧 to_jsonb(?::text) 把任意文本存成 jsonb
     * 字符串，读回文本 = JSON 字符串字面量（外围引号 + 内容转义）。反转义必须
     * 单遍扫描——顺序 replace 对「反斜杠+引号」(\\\") 序列不正确。PG jsonb
     * 文本转义对可见字符只产生 \" 与 \\ 两种（控制字符走反斜杠 u 转义形式，本表不存）。
     */
    private static String stripJsonQuotes(String raw) {
        if (raw == null || raw.length() < 2 || !raw.startsWith("\"") || !raw.endsWith("\"")) {
            return raw;
        }
        String unquoted = raw.substring(1, raw.length() - 1);
        StringBuilder out = new StringBuilder(unquoted.length());
        for (int i = 0; i < unquoted.length(); i++) {
            char c = unquoted.charAt(i);
            if (c == '\\' && i + 1 < unquoted.length()) {
                // \" -> " ；\\ -> \ ；未知转义原样保留（反斜杠+字符）
                char next = unquoted.charAt(++i);
                out.append(next);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    public void upsert(long userId, String configKey, String rawValue) {
        // ON CONFLICT 分支必须直取 EXCLUDED.value（已是本插入 to_jsonb 后的 jsonb）：
        // 若写 to_jsonb(EXCLUDED.value::text)，::text 会把 jsonb 字符串标量还原成
        // 带引号转义的 JSON 文本、再被 to_jsonb 包一层——二次写入起双重编码
        // （票 M2-05 首个 JSON 类配置 + 二次 PUT 覆盖暴露）。
        jdbc.update("""
                INSERT INTO user_config_values (user_id, config_key, value, updated_at)
                VALUES (?, ?, to_jsonb(?::text), now())
                ON CONFLICT (user_id, config_key)
                DO UPDATE SET value = EXCLUDED.value, updated_at = now()
                """, userId, configKey, rawValue);
    }

    public void delete(long userId, String configKey) {
        jdbc.update("DELETE FROM user_config_values WHERE user_id = ? AND config_key = ?",
                userId, configKey);
    }

    /**
     * 票 M5-05 订阅面查询：某 config_key 下显式覆盖值为 rawValue 的用户 id 集合
     * （排除 SYSTEM 层 0 号用户）。值列 jsonb 以 to_jsonb(?::text) 同构比较——
     * BOOL 键经 SettingResolveQryExe 写入侧归一化（'true'/'false'）后落库为 jsonb
     * 字符串标量，等值匹配即订阅命中（报表推送订阅集合；不做 SYSTEM 层放量，
     * V26 迁移头）。读路径无 stripJsonQuotes 需要：比较在库内完成。
     */
    public List<Long> findUserIdsByValue(String configKey, String rawValue) {
        return jdbc.query("""
                SELECT user_id FROM user_config_values
                WHERE config_key = ? AND user_id <> ? AND value = to_jsonb(?::text)
                ORDER BY user_id
                """, (rs, i) -> rs.getLong(1), configKey, SYSTEM_USER_ID, rawValue);
    }
}
