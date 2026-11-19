package com.cosine.stock.infrastructure.storage.backtest;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * backtest_runs 留痕表访问（V40；结构仿 {@link com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository}
 * ——jsonb 显式 {@code ?::jsonb} 写 / {@code ::text} 读，stringtype=unspecified）。
 *
 * <p>写侧只进不改（append-only：同 run_key 重跑是新行），有界历史在
 * {@link #trimTo}（每用户保留最近 N 条，超出删最旧）。读谓词全部携带
 * user_id——跨用户查无此条，不泄漏存在性。
 */
@Repository
public class BacktestRunRepository {

    /** 单行投影（jsonb 列读为 ::text 文本）。 */
    public record BacktestRunRow(long id, String runKey, long userId, String requestJson,
                                 String strategyId, LocalDate startDate, LocalDate endDate,
                                 String status, String errorSummary, Long durationMs,
                                 String metricsJson, String dataRevisionsJson, Instant createdAt) {
    }

    private static final int MAX_KEEP = 50;

    private final JdbcTemplate jdbc;

    public BacktestRunRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 追加一行运行留痕（终态一次写入；status SUCCEEDED/FAILED/CANCELLED）。 */
    public void insert(String runKey, long userId, String requestJson, String strategyId,
                       LocalDate startDate, LocalDate endDate, String status,
                       String errorSummary, Long durationMs, String metricsJson,
                       String dataRevisionsJson) {
        jdbc.update("""
                INSERT INTO backtest_runs (run_key, user_id, request_json, strategy_id,
                                           start_date, end_date, status, error_summary,
                                           duration_ms, metrics_json, data_revisions_json)
                VALUES (?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                """, runKey, userId, requestJson, strategyId, startDate, endDate,
                status, errorSummary, durationMs, metricsJson, dataRevisionsJson);
    }

    /** 本人 runs 倒序（新在前；limit 由调用方钳制）。 */
    public List<BacktestRunRow> findRecentByUser(long userId, int limit) {
        return jdbc.query("""
                SELECT id, run_key, user_id, request_json::text AS request_json, strategy_id,
                       start_date, end_date, status, error_summary, duration_ms,
                       metrics_json::text AS metrics_json,
                       data_revisions_json::text AS data_revisions_json, created_at
                FROM backtest_runs
                WHERE user_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """, BacktestRunRepository::map, userId, limit);
    }

    /**
     * 本人单条（run_key 定位；同 key 强制重跑多行取最新——「当前那次」语义）。
     * 跨用户/不存在 → empty，不泄漏存在性。
     */
    public Optional<BacktestRunRow> findByUserAndKey(long userId, String runKey) {
        List<BacktestRunRow> rows = jdbc.query("""
                SELECT id, run_key, user_id, request_json::text AS request_json, strategy_id,
                       start_date, end_date, status, error_summary, duration_ms,
                       metrics_json::text AS metrics_json,
                       data_revisions_json::text AS data_revisions_json, created_at
                FROM backtest_runs
                WHERE user_id = ? AND run_key = ?
                ORDER BY created_at DESC, id DESC
                LIMIT 1
                """, BacktestRunRepository::map, userId, runKey);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    /** 有界历史：保留该用户最近 {@code keep} 条，超出删最旧（写入侧调用）。 */
    public void trimTo(long userId, int keep) {
        jdbc.update("""
                DELETE FROM backtest_runs
                WHERE user_id = ? AND id NOT IN (
                    SELECT id FROM backtest_runs WHERE user_id = ?
                    ORDER BY created_at DESC, id DESC LIMIT ?
                )
                """, userId, userId, keep);
    }

    private static BacktestRunRow map(ResultSet rs, int i) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        long duration = rs.getLong("duration_ms");
        boolean durationNull = rs.wasNull();   // wasNull 只反映最后一次读取——必须紧跟 getLong
        return new BacktestRunRow(
                rs.getLong("id"),
                rs.getString("run_key"),
                rs.getLong("user_id"),
                rs.getString("request_json"),
                rs.getString("strategy_id"),
                rs.getObject("start_date", LocalDate.class),
                rs.getObject("end_date", LocalDate.class),
                rs.getString("status"),
                rs.getString("error_summary"),
                durationNull ? null : duration,
                rs.getString("metrics_json"),
                rs.getString("data_revisions_json"),
                created == null ? null : created.toInstant());
    }
}
