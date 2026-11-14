package com.cosine.stock.infrastructure.storage.factor;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * research_candidates 表访问（票 M4-07，V18；TSP app/backtest/candidates.py
 * CandidateStore 的 PG 对应物——JSON 文件 → per-user 表，spec Implementation
 * Decisions）。轻量存取：promote/publish 升格动作归 M4.5（spec Further Notes）。
 *
 * <p>用户隔离：全部读写谓词携带 user_id（票03 审查教训）——TSP 单用户文件体系
 * 无此维度，本仓加密（列表面/单条/PATCH/DELETE 全限定）。
 */
@Repository
public class ResearchCandidateRepository {

    /** 每用户候选上限（candidates.py MAX_CANDIDATES）。 */
    public static final int MAX_CANDIDATES = 200;

    private final JdbcTemplate jdbc;

    public ResearchCandidateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 候选行（configJson/metricsJson 为白名单过滤后的 jsonb 文本）。 */
    public record CandidateRow(String id, long userId, String kind, String name, String sourceId,
                               String configJson, String metricsJson, LocalDate dataAsOf,
                               String status, Instant createdAt, Instant updatedAt) {
    }

    private static final String SELECT_COLUMNS = """
            SELECT id, user_id, kind, name, source_id, config::text AS config,
                   metrics::text AS metrics, data_as_of, status, created_at, updated_at
            FROM research_candidates
            """;

    /** 新建（uuid hex 32 服务端生成——TSP uuid4().hex 同形态）。 */
    public String insert(long userId, String kind, String name, String sourceId,
                         String configJson, String metricsJson, LocalDate dataAsOf, String status) {
        String id = UUID.randomUUID().toString().replace("-", "");
        jdbc.update("""
                INSERT INTO research_candidates (id, user_id, kind, name, source_id, config,
                                                 metrics, data_as_of, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, now(), now())
                """, id, userId, kind, name, sourceId, configJson, metricsJson, dataAsOf, status);
        return id;
    }

    /** 该用户候选列表（创建倒序——TSP items.insert(0) 新者在前语义）。 */
    public List<CandidateRow> list(long userId) {
        return jdbc.query(SELECT_COLUMNS
                        + " WHERE user_id = ? ORDER BY created_at DESC, id ASC",
                ResearchCandidateRepository::row, userId);
    }

    /** 该用户候选计数（上限护栏）。 */
    public long count(long userId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM research_candidates WHERE user_id = ?",
                Long.class, userId);
        return count == null ? 0L : count;
    }

    /** 单条（用户隔离；跨用户/不存在 → empty）。 */
    public Optional<CandidateRow> find(long userId, String id) {
        List<CandidateRow> hits = jdbc.query(
                SELECT_COLUMNS + " WHERE user_id = ? AND id = ?",
                ResearchCandidateRepository::row, userId, id);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 改名/改状态（null = 不改）；返回是否命中。 */
    public boolean update(long userId, String id, String name, String status) {
        if (name == null && status == null) {
            return find(userId, id).isPresent();
        }
        if (name != null && status != null) {
            return jdbc.update("""
                    UPDATE research_candidates SET name = ?, status = ?, updated_at = now()
                    WHERE user_id = ? AND id = ?
                    """, name, status, userId, id) > 0;
        }
        if (name != null) {
            return jdbc.update("""
                    UPDATE research_candidates SET name = ?, updated_at = now()
                    WHERE user_id = ? AND id = ?
                    """, name, userId, id) > 0;
        }
        return jdbc.update("""
                UPDATE research_candidates SET status = ?, updated_at = now()
                WHERE user_id = ? AND id = ?
                """, status, userId, id) > 0;
    }

    /** 删除（用户隔离）；返回是否命中。 */
    public boolean delete(long userId, String id) {
        return jdbc.update("DELETE FROM research_candidates WHERE user_id = ? AND id = ?",
                userId, id) > 0;
    }

    private static CandidateRow row(ResultSet rs, int i) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        Date dataAsOf = rs.getDate("data_as_of");
        return new CandidateRow(rs.getString("id"), rs.getLong("user_id"), rs.getString("kind"),
                rs.getString("name"), rs.getString("source_id"), rs.getString("config"),
                rs.getString("metrics"), dataAsOf == null ? null : dataAsOf.toLocalDate(),
                rs.getString("status"),
                created == null ? null : created.toInstant(),
                updated == null ? null : updated.toInstant());
    }
}
