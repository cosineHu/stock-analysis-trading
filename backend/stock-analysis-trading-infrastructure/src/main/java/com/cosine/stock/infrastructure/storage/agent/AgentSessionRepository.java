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

    /** 单条会话行。 */
    public record AgentSessionRow(String id, long userId, String title, String keySource,
                                  Instant createdAt, Instant updatedAt) {
    }

    public void insert(String id, long userId, String title, String keySource) {
        jdbc.update("""
                INSERT INTO agent_sessions (id, user_id, title, key_source)
                VALUES (?, ?, ?, ?)
                """, id, userId, title, keySource);
    }

    public Optional<AgentSessionRow> findById(String id) {
        List<AgentSessionRow> rows = jdbc.query("""
                SELECT id, user_id, title, key_source, created_at, updated_at
                FROM agent_sessions WHERE id = ?
                """, (rs, i) -> new AgentSessionRow(
                rs.getString("id"), rs.getLong("user_id"), rs.getString("title"),
                rs.getString("key_source"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()), id);
        return rows.stream().findFirst();
    }

    /** 某用户会话列表（新→旧）。 */
    public List<AgentSessionRow> findByUser(long userId, int limit) {
        return jdbc.query("""
                SELECT id, user_id, title, key_source, created_at, updated_at
                FROM agent_sessions WHERE user_id = ?
                ORDER BY created_at DESC LIMIT ?
                """, (rs, i) -> new AgentSessionRow(
                rs.getString("id"), rs.getLong("user_id"), rs.getString("title"),
                rs.getString("key_source"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()), userId, limit);
    }

    public void touch(String id) {
        jdbc.update("UPDATE agent_sessions SET updated_at = ? WHERE id = ?",
                Timestamp.from(Instant.now()), id);
    }
}
