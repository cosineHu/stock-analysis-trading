package com.cosine.stock.infrastructure.storage.agent;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 研究 Agent 会话仓储（票 M6-04，V27）。JdbcTemplate 直写（ScreenerRunRepository
 * 同风格；jsonb 由 stringtype=unspecified 连接参数承接）。
 */
@Repository
public class AgentSessionRepository {

    private final JdbcTemplate jdbc;

    public AgentSessionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 单条会话行（票 M8-04 增 roleId：投研角色，null=neutral——V28 列
     * agent_sessions.role_id，六值枚举校验归 app 层 ResearchRoles）。
     */
    public record AgentSessionRow(String id, long userId, String title, String keySource,
                                  String roleId, Instant createdAt, Instant updatedAt) {
    }

    /** M6 兼容签名（无角色信息，role_id 落 NULL）。 */
    public void insert(String id, long userId, String title, String keySource) {
        insert(id, userId, title, keySource, null);
    }

    public void insert(String id, long userId, String title, String keySource, String roleId) {
        jdbc.update("""
                INSERT INTO agent_sessions (id, user_id, title, key_source, role_id)
                VALUES (?, ?, ?, ?, ?)
                """, id, userId, title, keySource, roleId);
    }

    /** 会话角色更新（票 M8-04：续轮显式换角色时同步落库；id 不存在静默无行）。 */
    public void updateRole(String sessionId, String roleId) {
        jdbc.update("UPDATE agent_sessions SET role_id = ? WHERE id = ?", roleId, sessionId);
    }

    public Optional<AgentSessionRow> findById(String id) {
        List<AgentSessionRow> rows = jdbc.query("""
                SELECT id, user_id, title, key_source, role_id, created_at, updated_at
                FROM agent_sessions WHERE id = ?
                """, (rs, i) -> new AgentSessionRow(
                rs.getString("id"), rs.getLong("user_id"), rs.getString("title"),
                rs.getString("key_source"), rs.getString("role_id"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()), id);
        return rows.stream().findFirst();
    }

    /** 某用户会话列表（新→旧）。 */
    public List<AgentSessionRow> findByUser(long userId, int limit) {
        return jdbc.query("""
                SELECT id, user_id, title, key_source, role_id, created_at, updated_at
                FROM agent_sessions WHERE user_id = ?
                ORDER BY created_at DESC LIMIT ?
                """, (rs, i) -> new AgentSessionRow(
                rs.getString("id"), rs.getLong("user_id"), rs.getString("title"),
                rs.getString("key_source"), rs.getString("role_id"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()), userId, limit);
    }

    public void touch(String id) {
        jdbc.update("UPDATE agent_sessions SET updated_at = ? WHERE id = ?",
                Timestamp.from(Instant.now()), id);
    }
}
