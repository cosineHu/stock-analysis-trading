package com.cosine.stock.infrastructure.storage.event;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 事件域仓储（票 M8-01，V28）。手工事件（source=manual）落库；窗口规则事件
 * （source=rule）现算不落库（日历聚合时合并）；event_analyses 幂等复用
 * （UNIQUE(event_id)，DataIntegrityViolationException 归复用——调用方处理）。
 */
@Repository
public class EventRepository {

    private final JdbcTemplate jdbc;

    public EventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单条事件行。 */
    public record EventRow(String id, String kind, String title, LocalDate startDate,
                           LocalDate endDate, String scope, String source, String note,
                           Long createdBy, Instant createdAt) {
    }

    public void insertManual(String id, String title, LocalDate start, LocalDate end,
                             String scope, String note, long createdBy) {
        jdbc.update("""
                INSERT INTO events (id, kind, title, start_date, end_date, scope, source, note, created_by)
                VALUES (?, 'manual', ?, ?, ?, ?, 'manual', ?, ?)
                """, id, title, start, end, scope, note, createdBy);
    }

    /** 窗口重叠的手工事件（日历聚合用；按开始日升序）。 */
    public List<EventRow> findManualOverlapping(LocalDate start, LocalDate end) {
        return jdbc.query("""
                SELECT id, kind, title, start_date, end_date, scope, source, note, created_by, created_at
                FROM events
                WHERE source = 'manual' AND start_date <= ? AND end_date >= ?
                ORDER BY start_date
                """, (rs, i) -> row(rs), end, start);
    }

    public Optional<EventRow> findById(String id) {
        return jdbc.query("""
                SELECT id, kind, title, start_date, end_date, scope, source, note, created_by, created_at
                FROM events WHERE id = ?
                """, (rs, i) -> row(rs), id).stream().findFirst();
    }

    private static EventRow row(ResultSet rs) throws SQLException {
        return new EventRow(rs.getString("id"), rs.getString("kind"), rs.getString("title"),
                rs.getDate("start_date").toLocalDate(), rs.getDate("end_date").toLocalDate(),
                rs.getString("scope"), rs.getString("source"), rs.getString("note"),
                (Long) rs.getObject("created_by"),
                rs.getTimestamp("created_at").toInstant());
    }

    // ── event_analyses ──────────────────────────────────────────────────

    /** 单条 AI 分析行（verdict/provenance 为 JSON 文本）。 */
    public record AnalysisRow(long id, String eventId, String verdictJson,
                              String provenanceJson, Instant createdAt) {
    }

    public void insertAnalysis(String eventId, String verdictJson, String provenanceJson) {
        jdbc.update("""
                INSERT INTO event_analyses (event_id, verdict, provenance)
                VALUES (?, ?::jsonb, ?::jsonb)
                """, eventId, verdictJson, provenanceJson);
    }

    public Optional<AnalysisRow> findAnalysis(String eventId) {
        return jdbc.query("""
                SELECT id, event_id, verdict, provenance, created_at
                FROM event_analyses WHERE event_id = ?
                """, (rs, i) -> new AnalysisRow(rs.getLong("id"), rs.getString("event_id"),
                rs.getString("verdict"), rs.getString("provenance"),
                rs.getTimestamp("created_at").toInstant()), eventId).stream().findFirst();
    }
}
