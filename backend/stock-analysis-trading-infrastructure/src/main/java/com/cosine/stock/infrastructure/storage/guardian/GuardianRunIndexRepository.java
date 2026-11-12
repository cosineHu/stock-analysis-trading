package com.cosine.stock.infrastructure.storage.guardian;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * guardian_runs 索引表访问（V37；结构仿 {@link com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository}
 * ——jsonb 显式 {@code ?::jsonb} 写 / {@code ::text} 读，stringtype=unspecified）。
 *
 * <p>状态机（V37 CHECK 同集，spec 关键决定 2 收窄）：queued/running/cancelling
 * 三未终态 + succeeded/failed/cancelled/interrupted 四终态无出边——非法迁移在
 * {@link #updateStatus} 抛 IllegalArgumentException；启动恢复走
 * {@link #markAllInterrupted()}（GuardianRunIndexStartupRecovery @PostConstruct，
 * 「无进程句柄即无活任务」无条件出清）。
 *
 * <p>用户隔离：全部用户面读写谓词携带 user_id；跨用户/不存在 → 0 行/empty，
 * 不泄漏存在性。signature 去重仅 scheduled 路径消费（手动恒 force 不过此键）。
 */
@Repository
public class GuardianRunIndexRepository {

    // ── 状态常量（V37 CHECK 同集）──

    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_CANCELLING = "cancelling";

    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_CANCELLED = "cancelled";
    public static final String STATUS_INTERRUPTED = "interrupted";

    private static final Set<String> TERMINAL = Set.of(STATUS_SUCCEEDED, STATUS_FAILED,
            STATUS_CANCELLED, STATUS_INTERRUPTED);

    /**
     * 迁移白名单（上游 mining_jobs.py 状态机的 guardian 收窄面）：
     * queued → running/cancelling/failed/cancelled/interrupted；
     * running → succeeded/failed/cancelled/cancelling/interrupted；
     * cancelling → succeeded/cancelled/failed/interrupted（取消与完成竞态：
     * 收尾先行照常落 succeeded，拒绝会让 run 卡死 cancelling 占用单飞面）。
     */
    private static final Map<String, Set<String>> ALLOWED_TRANSITIONS = Map.of(
            STATUS_QUEUED, Set.of(STATUS_RUNNING, STATUS_CANCELLING, STATUS_FAILED,
                    STATUS_CANCELLED, STATUS_INTERRUPTED),
            STATUS_RUNNING, Set.of(STATUS_SUCCEEDED, STATUS_FAILED, STATUS_CANCELLED,
                    STATUS_CANCELLING, STATUS_INTERRUPTED),
            STATUS_CANCELLING, Set.of(STATUS_SUCCEEDED, STATUS_CANCELLED,
                    STATUS_FAILED, STATUS_INTERRUPTED));

    private final JdbcTemplate jdbc;

    public GuardianRunIndexRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 索引行（requestJson/summaryJson 为 jsonb 文本；summary 可空）。 */
    public record GuardianRunRow(String runId, long userId, String status, String source,
                                 String signature, String requestJson, String summaryJson,
                                 Instant createdAt, Instant updatedAt) {
    }

    // ── 注册 / 状态机 ──

    /** 注册新 run（status=queued；PK 冲突即重复注册 fail-closed）。 */
    public void insert(String runId, long userId, String source, String signature,
                       String requestJson) {
        jdbc.update("""
                INSERT INTO guardian_runs (run_id, user_id, status, source, signature, request,
                                           created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, now(), now())
                """, runId, userId, STATUS_QUEUED, source, signature, requestJson);
    }

    /**
     * 状态迁移（白名单 fail-closed）：跨用户/不存在 → 0（先于白名单校验，不泄漏
     * 存在性）；非法迁移 → IllegalArgumentException；CAS 条件更新（竞态输家 → 0）。
     */
    public int updateStatus(long userId, String runId, String newStatus) {
        List<String> current = jdbc.queryForList(
                "SELECT status FROM guardian_runs WHERE user_id = ? AND run_id = ?",
                String.class, userId, runId);
        if (current.isEmpty()) {
            return 0;
        }
        Set<String> allowed = ALLOWED_TRANSITIONS.get(current.getFirst());
        if (allowed == null || !allowed.contains(newStatus)) {
            throw new IllegalArgumentException("illegal guardian run status transition: %s -> %s"
                    .formatted(current.getFirst(), newStatus));
        }
        return jdbc.update("""
                UPDATE guardian_runs SET status = ?, updated_at = now()
                WHERE user_id = ? AND run_id = ? AND status = ?
                """, newStatus, userId, runId, current.getFirst());
    }

    // ── 查询 ──

    /** 该用户 run 列表（新在前；limit 已由调用方钳 1..100）。 */
    public List<GuardianRunRow> findRecentByUser(long userId, int limit) {
        return jdbc.query("""
                SELECT run_id, user_id, status, source, signature,
                       request::text AS request, summary::text AS summary,
                       created_at, updated_at
                FROM guardian_runs
                WHERE user_id = ?
                ORDER BY created_at DESC, run_id ASC
                LIMIT ?
                """, (rs, i) -> row(rs), userId, Math.max(1, limit));
    }

    /** 单条 run（用户隔离授权谓词）。 */
    public Optional<GuardianRunRow> findByUserAndRun(long userId, String runId) {
        List<GuardianRunRow> hits = jdbc.query("""
                SELECT run_id, user_id, status, source, signature,
                       request::text AS request, summary::text AS summary,
                       created_at, updated_at
                FROM guardian_runs
                WHERE user_id = ? AND run_id = ?
                """, (rs, i) -> row(rs), userId, runId);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.getFirst());
    }

    /** 全局单飞查询：存在任何 ACTIVE（未终态）run 即占用（跨用户全局互斥）。 */
    public Optional<GuardianRunRow> findAnyActive() {
        List<GuardianRunRow> hits = jdbc.query("""
                SELECT run_id, user_id, status, source, signature,
                       request::text AS request, summary::text AS summary,
                       created_at, updated_at
                FROM guardian_runs
                WHERE status IN ('queued', 'running', 'cancelling')
                ORDER BY created_at DESC, run_id ASC
                LIMIT 1
                """, (rs, i) -> row(rs));
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.getFirst());
    }

    /** scheduled 路径同指纹去重（同指纹未终态占用）。 */
    public Optional<GuardianRunRow> findActiveBySignature(String signature) {
        List<GuardianRunRow> hits = jdbc.query("""
                SELECT run_id, user_id, status, source, signature,
                       request::text AS request, summary::text AS summary,
                       created_at, updated_at
                FROM guardian_runs
                WHERE signature = ? AND status IN ('queued', 'running', 'cancelling')
                ORDER BY created_at DESC, run_id ASC
                LIMIT 1
                """, (rs, i) -> row(rs), signature);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.getFirst());
    }

    /** run_id 定位（claim 幂等：scheduled claim 判「同 run_id 行已存在」）。 */
    public boolean existsByRunId(String runId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM guardian_runs WHERE run_id = ?", Integer.class, runId);
        return count != null && count > 0;
    }

    // ── 结果回写 ──

    public int updateSummary(long userId, String runId, String summaryJson) {
        return jdbc.update("""
                UPDATE guardian_runs SET summary = ?::jsonb, updated_at = now()
                WHERE user_id = ? AND run_id = ?
                """, summaryJson, userId, runId);
    }

    /** error 文案回写（failed 终态伴随；SafeEcho 已在上游调用方消毒）。 */
    public int updateError(long userId, String runId, String error) {
        return jdbc.update("""
                UPDATE guardian_runs SET error = ?, updated_at = now()
                WHERE user_id = ? AND run_id = ?
                """, error, userId, runId);
    }

    /** 启动恢复：全部未终态行出清 interrupted（返回迁移行数）。 */
    public int markAllInterrupted() {
        return jdbc.update("""
                UPDATE guardian_runs SET status = ?, updated_at = now()
                WHERE status IN ('queued', 'running', 'cancelling')
                """, STATUS_INTERRUPTED);
    }

    /** 终态判定（registry 消费）。 */
    public static boolean isTerminal(String status) {
        return TERMINAL.contains(status);
    }

    private static GuardianRunRow row(ResultSet rs) throws SQLException {
        return new GuardianRunRow(
                rs.getString("run_id"),
                rs.getLong("user_id"),
                rs.getString("status"),
                rs.getString("source"),
                rs.getString("signature"),
                rs.getString("request"),
                rs.getString("summary"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
