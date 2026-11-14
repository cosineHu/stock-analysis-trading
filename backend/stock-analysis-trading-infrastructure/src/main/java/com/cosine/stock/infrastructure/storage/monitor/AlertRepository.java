package com.cosine.stock.infrastructure.storage.monitor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * alerts 访问（票 M3-04，V14 单表；JdbcTemplate 纯 store——「毫秒 ts + 完整
 * AlertEvent jsonb + (user_id, ts) 索引」的读写形与 MonitorRuleRepository 同款，
 * jsonb 双向沿用 stringtype=unspecified + {@code ?::jsonb} 写 / {@code ::text}
 * 读的既有惯例）。
 *
 * <p>语义镜像 TSP app/services/alert_store.py（port-trace 同票登记）：
 * jsonl 追加 → INSERT；list_recent（近 N 天 + source/type 过滤 + ts 倒序 +
 * limit 截断）→ 参数化 SELECT；clear → 全删回行数；delete_one（按 ts 删首条）
 * → 按 ts 删（本侧无「首条」概念，同 ts 全删、返回删除行数）；prune（保留窗
 * 清理）→ {@link #pruneBefore}（写时惰性调用，不建定时任务）。
 *
 * <p>用户隔离：全部谓词携带 user_id（含按 ts 删——票03 审查教训收口）。
 */
@Repository
public class AlertRepository {

    private final JdbcTemplate jdbc;

    public AlertRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单条告警行（payloadJson 为完整 AlertEvent JSON 文本；ts 毫秒 epoch）。 */
    public record AlertRow(long id, long ts, long userId, String ruleId,
                           String source, String type, String payloadJson) {
    }

    /** 插入一条触发记录，返回生成的 id（INSERT ... RETURNING 原子取号）。 */
    public long insert(long userId, long ts, String ruleId, String source, String type,
                       String payloadJson) {
        Long id = jdbc.queryForObject("""
                INSERT INTO alerts (ts, user_id, rule_id, source, type, payload)
                VALUES (?, ?, ?, ?, ?, ?::jsonb)
                RETURNING id
                """, Long.class, ts, userId, ruleId, source, type, payloadJson);
        return id == null ? 0L : id;
    }

    /**
     * 查询（TSP list_recent 同语义）：ts &gt;= cutoff、可选 source/type 精确过滤、
     * ts 倒序、limit 截断。limit &lt;= 0 视为 1（护栏在 app 层先行收敛）。
     */
    public List<AlertRow> list(long userId, long cutoffTs, int limit,
                               String source, String type) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, ts, user_id, rule_id, source, type, payload::text AS payload
                FROM alerts
                WHERE user_id = ? AND ts >= ?
                """);
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.add(cutoffTs);
        if (source != null && !source.isBlank()) {
            sql.append(" AND source = ?");
            args.add(source);
        }
        if (type != null && !type.isBlank()) {
            sql.append(" AND type = ?");
            args.add(type);
        }
        sql.append(" ORDER BY ts DESC, id DESC LIMIT ?");
        args.add(Math.max(1, limit));
        return jdbc.query(sql.toString(), (rs, i) -> row(rs), args.toArray());
    }

    /** 该用户告警总数（GET /api/alerts 的 total；TSP alert_store.count 同语义——非过滤计数）。 */
    public long count(long userId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM alerts WHERE user_id = ?", Long.class, userId);
        return count == null ? 0L : count;
    }

    /** 单条（用户隔离；无 → empty。按 ts 定位展示面用）。 */
    public Optional<AlertRow> latestAt(long userId, long ts) {
        List<AlertRow> hits = jdbc.query("""
                SELECT id, ts, user_id, rule_id, source, type, payload::text AS payload
                FROM alerts
                WHERE user_id = ? AND ts = ?
                ORDER BY id DESC
                LIMIT 1
                """, (rs, i) -> row(rs), userId, ts);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 清空本人全部记录，返回清除条数（TSP clear 同语义）。 */
    public int deleteAll(long userId) {
        Integer deleted = jdbc.update("DELETE FROM alerts WHERE user_id = ?", userId);
        return deleted == null ? 0 : deleted;
    }

    /** 删除本人指定 ts 的记录（同 ts 全删），返回删除行数；0 = 不存在/他人记录。 */
    public int deleteByTs(long userId, long ts) {
        Integer deleted = jdbc.update(
                "DELETE FROM alerts WHERE user_id = ? AND ts = ?", userId, ts);
        return deleted == null ? 0 : deleted;
    }

    /** 保留窗口惰性清理：删除本人 ts &lt; cutoff 的记录，返回删除行数。 */
    public int pruneBefore(long userId, long cutoffTs) {
        Integer deleted = jdbc.update(
                "DELETE FROM alerts WHERE user_id = ? AND ts < ?", userId, cutoffTs);
        return deleted == null ? 0 : deleted;
    }

    /** 条数上限惰性清理（TSP MAX_RECORDS 镜像）：只保留最新 maxRecords 条，超出删除。 */
    public int capLatest(long userId, int maxRecords) {
        Integer deleted = jdbc.update("""
                DELETE FROM alerts WHERE id IN (
                    SELECT id FROM alerts WHERE user_id = ?
                    ORDER BY ts DESC, id DESC OFFSET ?
                )""", userId, maxRecords);
        return deleted == null ? 0 : deleted;
    }

    private static AlertRow row(ResultSet rs) throws SQLException {
        return new AlertRow(rs.getLong("id"), rs.getLong("ts"), rs.getLong("user_id"),
                rs.getString("rule_id"), rs.getString("source"), rs.getString("type"),
                rs.getString("payload"));
    }
}
