package com.cosine.stock.infrastructure.storage.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 研究 Agent 会话消息仓储（票 M6-04，V27）。消息追加式落库（用户消息发起即写、
 * 助手消息终态写），历史回放按 id 升序。
 */
@Repository
public class AgentMessageRepository {

    private final JdbcTemplate jdbc;

    public AgentMessageRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单条消息行。 */
    public record AgentMessageRow(long id, String sessionId, int turn, String role,
                                  String content, JsonNode toolCalls,
                                  Integer promptTokens, Integer completionTokens,
                                  Integer totalTokens, Instant createdAt) {
    }

    public void insert(String sessionId, int turn, String role, String content,
                       JsonNode toolCalls, Integer promptTokens, Integer completionTokens,
                       Integer totalTokens) {
        jdbc.update("""
                INSERT INTO agent_messages
                    (session_id, turn, role, content, tool_calls,
                     prompt_tokens, completion_tokens, total_tokens)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?)
                """, sessionId, turn, role, content,
                toolCalls == null ? null : toolCalls.toString(),
                promptTokens, completionTokens, totalTokens);
    }

    /** 会话全部消息（id 升序 = 时间序）。 */
    public List<AgentMessageRow> findBySession(String sessionId) {
        return jdbc.query("""
                SELECT id, session_id, turn, role, content, tool_calls,
                       prompt_tokens, completion_tokens, total_tokens, created_at
                FROM agent_messages WHERE session_id = ? ORDER BY id
                """, (rs, i) -> new AgentMessageRow(
                rs.getLong("id"), rs.getString("session_id"), rs.getInt("turn"),
                rs.getString("role"), rs.getString("content"),
                asJson(rs.getString("tool_calls")),
                (Integer) rs.getObject("prompt_tokens"),
                (Integer) rs.getObject("completion_tokens"),
                (Integer) rs.getObject("total_tokens"),
                rs.getTimestamp("created_at").toInstant()), sessionId);
    }

    /** 当前最大轮次（无消息 → 0）。 */
    public int maxTurn(String sessionId) {
        List<Integer> rows = jdbc.query("""
                SELECT COALESCE(MAX(turn), 0) FROM agent_messages WHERE session_id = ?
                """, (rs, i) -> rs.getInt(1), sessionId);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    private static JsonNode asJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new ObjectMapper().readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }
}
