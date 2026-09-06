package com.cosine.stock.infrastructure.storage.llm;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * LLM 调用流水（ai_usage_logs，票16 AC5）：user/model/purpose/tokens/latency。
 * 复合读写均不映射实体（只追加 + recent 查询），走 JdbcTemplate。
 */
@Repository
public class LlmUsageLogStore {

    private final JdbcTemplate jdbc;

    public LlmUsageLogStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 一次调用记录；tokens 上游缺失时如实传 null。 */
    public record UsageEntry(Long userId, String providerType, String modelName, String purpose,
                             Integer promptTokens, Integer completionTokens, Integer totalTokens,
                             Long latencyMs) {
    }

    public void record(UsageEntry e) {
        jdbc.update("""
                INSERT INTO ai_usage_logs (user_id, provider_type, model_name, purpose,
                                           prompt_tokens, completion_tokens, total_tokens, latency_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, e.userId(), e.providerType(), e.modelName(), e.purpose(),
                e.promptTokens(), e.completionTokens(), e.totalTokens(), e.latencyMs());
    }

    /** 某用户最近的调用流水（新→旧）。 */
    public List<UsageEntry> recent(long userId, int limit) {
        return jdbc.query("""
                SELECT user_id, provider_type, model_name, purpose,
                       prompt_tokens, completion_tokens, total_tokens, latency_ms
                FROM ai_usage_logs WHERE user_id = ? ORDER BY id DESC LIMIT ?
                """, (rs, i) -> new UsageEntry(rs.getLong("user_id"), rs.getString("provider_type"),
                rs.getString("model_name"), rs.getString("purpose"),
                (Integer) rs.getObject("prompt_tokens"), (Integer) rs.getObject("completion_tokens"),
                (Integer) rs.getObject("total_tokens"), (Long) rs.getObject("latency_ms")),
                userId, limit);
    }

    public Optional<UsageEntry> latest(long userId) {
        List<UsageEntry> hits = recent(userId, 1);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }
}
