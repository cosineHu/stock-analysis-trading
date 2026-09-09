package com.cosine.stock.infrastructure.storage.mining;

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
 * mining_runs 索引表访问（票 M4.5-02，V20；JdbcTemplate 纯 store——TrackRepository
 * 同款：完整 jsonb + 显式 {@code ?::jsonb} 写 / {@code ::text} 读，stringtype=
 * unspecified 连接串）。文件 RunStore（DATA_DIR/research/mining/runs）为 sidecar
 * 原生权威，本表为 Java 授权/列表索引（V20 迁移头声明）——per-user 隔离、列表
 * 分页、signature 去重、启动恢复均在此承载。
 *
 * <p>状态机（迁移白名单 fail-closed）：queued/running/cancelling 三未终态，
 * succeeded/succeeded_with_budget_exhausted/failed/cancelled/interrupted/
 * skipped_prerequisite 六终态无出边——非法迁移在 {@link #updateStatus} 抛
 * IllegalArgumentException；启动恢复走 {@link #markAllInterrupted()}（M3/M4
 * 惯例：无进程句柄即无活任务，无条件出清路径）。
 *
 * <p>用户隔离：全部用户面读写谓词携带 user_id（票03 审查教训）；跨用户/不存在 →
 * 0 行/empty，不泄漏存在性。signature 去重查询语义（spec Q14）：同 user +
 * signature 且<b>未终态</b>才算占用，终态 run 不阻塞同参重提交/force 重跑。
 */
@Repository
public class MiningRunIndexRepository {

    // ─────────────────────────────────────────────── 状态常量（V20 CHECK 同集）

    /** 未终态三态（提交去重占用面 + 启动恢复出清面）。 */
    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_CANCELLING = "cancelling";

    /** 六终态（用户故事 6；白名单无出边）。 */
    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_SUCCEEDED_BUDGET_EXHAUSTED = "succeeded_with_budget_exhausted";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_CANCELLED = "cancelled";
    public static final String STATUS_INTERRUPTED = "interrupted";
    public static final String STATUS_SKIPPED_PREREQUISITE = "skipped_prerequisite";

    /**
     * 终态迁移白名单（key = 当前态，value = 允许迁往态；不在 key 中 = 终态，
     * 无出边）。语义（对照 TSP mining_jobs.py:53-83 逐边）：
     * queued → 启动 running / 取消路径 cancelling·cancelled / 启动失败 failed /
     * 前置缺失 skipped_prerequisite / 重启恢复 interrupted；
     * running → 计算终态 succeeded·succeeded_with_budget_exhausted·failed /
     * 取消路径 cancelling（兜底直达 cancelled）/ 前置缺失 skipped_prerequisite /
     * 重启恢复 interrupted；
     * cancelling → 取消信号已发后的收尾终态——cancelled·failed·interrupted，
     * <b>以及 succeeded·succeeded_with_budget_exhausted</b>（取消与完成竞态：
     * 信号已置但 worker 收尾先行——mining_manager.py:188 _finish_success 照常
     * transition，正面场景，拒绝会导致 run 卡死 cancelling 占用签名去重面）。
     */
    private static final Map<String, Set<String>> ALLOWED_TRANSITIONS = Map.of(
            STATUS_QUEUED, Set.of(STATUS_RUNNING, STATUS_CANCELLING, STATUS_FAILED,
                    STATUS_CANCELLED, STATUS_INTERRUPTED, STATUS_SKIPPED_PREREQUISITE),
            STATUS_RUNNING, Set.of(STATUS_SUCCEEDED, STATUS_SUCCEEDED_BUDGET_EXHAUSTED,
                    STATUS_FAILED, STATUS_CANCELLED, STATUS_CANCELLING, STATUS_INTERRUPTED,
                    STATUS_SKIPPED_PREREQUISITE),
            STATUS_CANCELLING, Set.of(STATUS_SUCCEEDED, STATUS_SUCCEEDED_BUDGET_EXHAUSTED,
                    STATUS_CANCELLED, STATUS_FAILED, STATUS_INTERRUPTED));

    private final JdbcTemplate jdbc;

    public MiningRunIndexRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 索引行（requestJson/summaryJson/artifactPathsJson 为 jsonb 文本；后两者可空）。 */
    public record MiningRunRow(String runId, long userId, String status, String source,
                               String signature, String requestJson, String summaryJson,
                               String artifactPathsJson, Instant createdAt, Instant updatedAt) {
    }

    // ─────────────────────────────────────────────── 注册 / 状态机

    /**
     * 注册新 run（status=queued；run_id 由服务端门房生成，PK 冲突即重复注册
     * fail-closed）。requestJson 经 app 层校验后的请求快照，原样 ?::jsonb 落库。
     */
    public void insert(String runId, long userId, String source, String signature,
                       String requestJson) {
        jdbc.update("""
                INSERT INTO mining_runs (run_id, user_id, status, source, signature, request,
                                         created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, now(), now())
                """, runId, userId, STATUS_QUEUED, source, signature, requestJson);
    }

    /**
     * 状态迁移（白名单 fail-closed）：跨用户/不存在 → 0（先于白名单校验，不泄漏
     * 存在性）；非法迁移（含终态出边、未知目标态）→ IllegalArgumentException；
     * 合法迁移带 {@code AND status = ?} 条件更新（CAS 语义，竞态输家 → 0）。
     */
    public int updateStatus(long userId, String runId, String newStatus) {
        List<String> current = jdbc.queryForList(
                "SELECT status FROM mining_runs WHERE user_id = ? AND run_id = ?",
                String.class, userId, runId);
        if (current.isEmpty()) {
            return 0;
        }
        Set<String> allowed = ALLOWED_TRANSITIONS.get(current.getFirst());
        if (allowed == null || !allowed.contains(newStatus)) {
            throw new IllegalArgumentException("illegal mining run status transition: %s -> %s"
                    .formatted(current.getFirst(), newStatus));
        }
        return jdbc.update("""
                UPDATE mining_runs SET status = ?, updated_at = now()
                WHERE user_id = ? AND run_id = ? AND status = ?
                """, newStatus, userId, runId, current.getFirst());
    }

    // ─────────────────────────────────────────────── 查询

    /** 该用户 run 列表（分页，created_at DESC——run_id 为同刻稳定次序）。 */
    public List<MiningRunRow> findByUser(long userId, int page, int size) {
        int pageSize = Math.max(1, size);
        int offset = Math.max(0, page) * pageSize;
        return jdbc.query("""
                SELECT run_id, user_id, status, source, signature,
                       request::text AS request, summary::text AS summary,
                       artifact_paths::text AS artifact_paths, created_at, updated_at
                FROM mining_runs
                WHERE user_id = ?
                ORDER BY created_at DESC, run_id ASC
                LIMIT ? OFFSET ?
                """, (rs, i) -> runRow(rs), userId, pageSize, offset);
    }

    /** 单条 run（用户隔离；跨用户/不存在 → empty——授权谓词面）。 */
    public Optional<MiningRunRow> findByUserAndRun(long userId, String runId) {
        List<MiningRunRow> hits = jdbc.query("""
                SELECT run_id, user_id, status, source, signature,
                       request::text AS request, summary::text AS summary,
                       artifact_paths::text AS artifact_paths, created_at, updated_at
                FROM mining_runs
                WHERE user_id = ? AND run_id = ?
                """, (rs, i) -> runRow(rs), userId, runId);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.getFirst());
    }

    /**
     * signature 去重查询：同 user + signature 且未终态（queued/running/cancelling）
     * 才算占用，命中 → 调用方归口 400/复用；终态 run 不占用（可同参重跑）。
     */
    public Optional<MiningRunRow> findActiveBySignature(long userId, String signature) {
        List<MiningRunRow> hits = jdbc.query("""
                SELECT run_id, user_id, status, source, signature,
                       request::text AS request, summary::text AS summary,
                       artifact_paths::text AS artifact_paths, created_at, updated_at
                FROM mining_runs
                WHERE user_id = ? AND signature = ?
                  AND status IN ('queued', 'running', 'cancelling')
                ORDER BY created_at DESC, run_id ASC
                LIMIT 1
                """, (rs, i) -> runRow(rs), userId, signature);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.getFirst());
    }

    // ─────────────────────────────────────────────── 结果回写

    /** 结果摘要回写（sidecar 终态后；summaryJson 可空 = 清空）。 */
    public int updateSummary(long userId, String runId, String summaryJson) {
        return jdbc.update("""
                UPDATE mining_runs SET summary = ?::jsonb, updated_at = now()
                WHERE user_id = ? AND run_id = ?
                """, summaryJson, userId, runId);
    }

    /** 产物路径清单回写（RunStore 文件路径的索引面；artifactPathsJson 可空 = 清空）。 */
    public int updateArtifactPaths(long userId, String runId, String artifactPathsJson) {
        return jdbc.update("""
                UPDATE mining_runs SET artifact_paths = ?::jsonb, updated_at = now()
                WHERE user_id = ? AND run_id = ?
                """, artifactPathsJson, userId, runId);
    }

    // ─────────────────────────────────────────────── 启动恢复

    /**
     * 该用户活跃 run 一律置 interrupted（门房定向出清面），返回迁移行数。
     */
    public int markInterruptedByUser(long userId) {
        return jdbc.update("""
                UPDATE mining_runs SET status = ?, updated_at = now()
                WHERE user_id = ? AND status IN ('queued', 'running', 'cancelling')
                """, STATUS_INTERRUPTED, userId);
    }

    /**
     * 全量启动恢复：queued/running/cancelling → interrupted（进程重启后内存
     * registry 必空——无进程句柄即无活任务，任何非终态行都属上次进程悬挂，
     * 无条件出清；M3/M4 惯例，PipelineScheduler @PostConstruct 恢复同款语义）。
     */
    public int markAllInterrupted() {
        return jdbc.update("""
                UPDATE mining_runs SET status = ?, updated_at = now()
                WHERE status IN ('queued', 'running', 'cancelling')
                """, STATUS_INTERRUPTED);
    }

    private static MiningRunRow runRow(ResultSet rs) throws SQLException {
        return new MiningRunRow(rs.getString("run_id"), rs.getLong("user_id"),
                rs.getString("status"), rs.getString("source"), rs.getString("signature"),
                rs.getString("request"), rs.getString("summary"), rs.getString("artifact_paths"),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
    }
}
