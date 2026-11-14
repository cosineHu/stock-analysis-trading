package com.cosine.stock.infrastructure.storage.datasource;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * SYSTEM 公共凭证池存储（sys_data_source_pool，票18）：JdbcTemplate 纯 store
 * （密文列与 user_secrets 同构，无实体映射需求 —— 池条目无用户级 CRUD 面）。
 * 写入：捐赠（donated_by 登记贡献标记）或管理员录入；读取：全局管道解密取 key（最新 enabled 条目）、
 * 管理员只读元数据列表（绝不回密文列）。
 */
@Repository
public class SysDataSourcePoolStore {

    private final JdbcTemplate jdbc;

    public SysDataSourcePoolStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 池条目（含密文 —— 仅在捐赠写入与管道解密瞬间使用，绝不出现在 API 响应）。 */
    public record PoolEntry(long id, String provider, String label,
                            byte[] ciphertext, byte[] iv, byte[] authTag, int keyVersion,
                            Long donatedBy, boolean enabled, Instant createdAt) {
    }

    /** 仅元数据（管理员列表形态：无密文列）。 */
    public record PoolEntryMeta(long id, String provider, String label, int keyVersion,
                                Long donatedBy, boolean enabled, boolean hasKey,
                                Instant createdAt) {
    }

    private static final String INSERT_SQL = """
            INSERT INTO sys_data_source_pool
                (provider, label, ciphertext, iv, auth_tag, key_version, donated_by, enabled, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, true, now())
            """;

    /** 捐赠/录入一条加密凭证（donatedBy = 贡献者 user_id，管理员录入为 null）；返回池条目 id。 */
    public long insertDonated(String provider, String label,
                              byte[] ciphertext, byte[] iv, byte[] authTag, int keyVersion,
                              Long donatedBy) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(INSERT_SQL, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, provider);
            if (label == null || label.isBlank()) {
                ps.setNull(2, Types.VARCHAR);
            } else {
                ps.setString(2, label);
            }
            bindCiphertext(ps, ciphertext, iv, authTag, keyVersion);
            if (donatedBy == null) {
                ps.setNull(7, Types.BIGINT);
            } else {
                ps.setLong(7, donatedBy);
            }
            return ps;
        }, keys);
        // PG 对 RETURN_GENERATED_KEYS 回传整行 → 只取 id 列（getKey() 多列时抛错）
        Number key = keys.getKeys() == null ? null : (Number) keys.getKeys().get("id");
        return key == null ? 0L : key.longValue();
    }

    /**
     * 最新一条 enabled 池凭证（provider 内 id 降序 = 最新捐赠/录入优先）。
     * 返回密文列，仅供解密瞬间使用；无可用条目 → empty。
     */
    public Optional<PoolEntry> latestEnabled(String provider) {
        List<PoolEntry> hits = jdbc.query("""
                SELECT id, provider, label, ciphertext, iv, auth_tag, key_version, donated_by, enabled, created_at
                FROM sys_data_source_pool WHERE provider = ? AND enabled = true
                ORDER BY id DESC LIMIT 1
                """, (rs, i) -> new PoolEntry(
                rs.getLong("id"), rs.getString("provider"), rs.getString("label"),
                rs.getBytes("ciphertext"), rs.getBytes("iv"), rs.getBytes("auth_tag"),
                rs.getInt("key_version"),
                rs.getObject("donated_by") == null ? null : rs.getLong("donated_by"),
                rs.getBoolean("enabled"), rs.getTimestamp("created_at").toInstant()),
                provider);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 管理员只读元数据列表（无密文列，票18 AC5）。 */
    public List<PoolEntryMeta> listMeta() {
        return jdbc.query("""
                SELECT id, provider, label, key_version, donated_by, enabled,
                       (ciphertext IS NOT NULL) AS has_key, created_at
                FROM sys_data_source_pool ORDER BY id
                """, (rs, i) -> new PoolEntryMeta(
                rs.getLong("id"), rs.getString("provider"), rs.getString("label"),
                rs.getInt("key_version"),
                rs.getObject("donated_by") == null ? null : rs.getLong("donated_by"),
                rs.getBoolean("enabled"), rs.getBoolean("has_key"),
                rs.getTimestamp("created_at").toInstant()));
    }

    private static void bindCiphertext(PreparedStatement ps, byte[] ciphertext, byte[] iv,
                                       byte[] authTag, int keyVersion) throws SQLException {
        if (ciphertext == null) {
            ps.setNull(3, Types.BINARY);
        } else {
            ps.setBytes(3, ciphertext);
        }
        if (iv == null) {
            ps.setNull(4, Types.BINARY);
        } else {
            ps.setBytes(4, iv);
        }
        if (authTag == null) {
            ps.setNull(5, Types.BINARY);
        } else {
            ps.setBytes(5, authTag);
        }
        ps.setInt(6, keyVersion);
    }
}
