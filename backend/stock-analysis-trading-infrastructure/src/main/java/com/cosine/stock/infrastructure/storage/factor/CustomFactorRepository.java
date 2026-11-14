package com.cosine.stock.infrastructure.storage.factor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * custom_factors 表访问（票 M4-06，V18；JdbcTemplate 纯 store——TrackRepository/
 * MonitorRuleRepository 同款）。上游 TSP 为 user_data JSON 文件
 * （app/factors/store.py），本仓入库 per-user（spec Implementation Decisions）。
 *
 * <p>用户隔离：全部用户面读写谓词携带 user_id（票03 审查教训）；启动装载
 * {@link #listAll()} 为引擎面全表扫（多用户因子共享注册表，票06 裁量）。
 * members jsonb 写显式 {@code ?::jsonb}、读 {@code ::text}（stringtype=
 * unspecified 连接串惯例）。
 */
@Repository
public class CustomFactorRepository {

    private final JdbcTemplate jdbc;

    public CustomFactorRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 因子定义行（membersJson 为 composite 成员表 jsonb 文本；custom 为 null）。 */
    public record CustomFactorRow(long id, long userId, String kind, String factorId,
                                  String label, String group, String formula, String membersJson,
                                  String description, String direction, String status, int version,
                                  boolean archived, Instant archivedAt,
                                  Instant createdAt, Instant updatedAt) {
    }

    private static final String SELECT_COLUMNS = """
            SELECT id, user_id, kind, factor_id, label, "group", formula,
                   members::text AS members, description, direction, status, version,
                   archived, archived_at, created_at, updated_at
            FROM custom_factors
            """;

    /** 保存（新建或版本提升覆盖——UNIQUE (user_id, factor_id) upsert）。 */
    public void upsert(long userId, String kind, String factorId, String label, String group,
                       String formula, String membersJson, String description, String direction,
                       String status, int version) {
        jdbc.update("""
                INSERT INTO custom_factors (user_id, kind, factor_id, label, "group", formula,
                                            members, description, direction, status, version,
                                            created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, now(), now())
                ON CONFLICT (user_id, factor_id) DO UPDATE SET
                    kind = EXCLUDED.kind,
                    label = EXCLUDED.label,
                    "group" = EXCLUDED."group",
                    formula = EXCLUDED.formula,
                    members = EXCLUDED.members,
                    description = EXCLUDED.description,
                    direction = EXCLUDED.direction,
                    status = EXCLUDED.status,
                    version = EXCLUDED.version,
                    updated_at = now()
                """, userId, kind, factorId, label, group, formula, membersJson,
                description, direction, status, version);
    }

    /** 该用户全部定义（id 升序 = 创建序）。 */
    public List<CustomFactorRow> list(long userId) {
        return jdbc.query(SELECT_COLUMNS + " WHERE user_id = ? ORDER BY id ASC",
                CustomFactorRepository::row, userId);
    }

    /** 全表（启动装载面；id 升序——TSP 文件字母序加载惯例的 id 序对应物）。 */
    public List<CustomFactorRow> listAll() {
        return jdbc.query(SELECT_COLUMNS + " ORDER BY id ASC", CustomFactorRepository::row);
    }

    /** 单条（用户隔离；跨用户/不存在 → empty）。 */
    public Optional<CustomFactorRow> find(long userId, String factorId) {
        List<CustomFactorRow> hits = jdbc.query(
                SELECT_COLUMNS + " WHERE user_id = ? AND factor_id = ?",
                CustomFactorRepository::row, userId, factorId);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 删除（用户隔离）；返回是否命中。 */
    public boolean delete(long userId, String factorId) {
        return jdbc.update("DELETE FROM custom_factors WHERE user_id = ? AND factor_id = ?",
                userId, factorId) > 0;
    }

    /**
     * 归档/恢复（用户隔离；TSP v0.3.35 回移）：只改标记位与时间戳，
     * 不触碰 status/version/注册表。返回是否命中。
     */
    public boolean setArchived(long userId, String factorId, boolean archived) {
        return jdbc.update("""
                UPDATE custom_factors
                SET archived = ?, archived_at = CASE WHEN ? THEN now() ELSE NULL END,
                    updated_at = now()
                WHERE user_id = ? AND factor_id = ?
                """, archived, archived, userId, factorId) > 0;
    }

    private static CustomFactorRow row(ResultSet rs, int i) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        Timestamp archivedAt = rs.getTimestamp("archived_at");
        // getString 对 SQL NULL 直接返回 null（不用 wasNull——中间穿插的其他
        // getString 读取会让 wasNull 指位错位）
        return new CustomFactorRow(rs.getLong("id"), rs.getLong("user_id"), rs.getString("kind"),
                rs.getString("factor_id"), rs.getString("label"), rs.getString("group"),
                rs.getString("formula"), rs.getString("members"),
                rs.getString("description"), rs.getString("direction"), rs.getString("status"),
                rs.getInt("version"), rs.getBoolean("archived"),
                archivedAt == null ? null : archivedAt.toInstant(),
                created == null ? null : created.toInstant(),
                updated == null ? null : updated.toInstant());
    }
}
