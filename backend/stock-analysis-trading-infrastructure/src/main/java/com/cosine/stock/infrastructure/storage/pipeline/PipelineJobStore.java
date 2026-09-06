package com.cosine.stock.infrastructure.storage.pipeline;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * pipeline_jobs 访问（票15）。复合唯一键 (job_name, trade_date) = 幂等键（§12.5），
 * 不适配 Spring Data @Id 模型，用 JdbcTemplate upsert 实现。
 *
 * <p>状态机：claim（RUNNING）→ succeed / fail。claim 的非强制路径：
 * 不存在 → 插入 RUNNING（首个执行者）；已 SUCCEEDED → 拒绝（同日幂等跳过）；
 * FAILED（上次失败/被重启中断）→ 允许重置续跑。强制路径（admin 手动重跑）
 * 无条件重置为 RUNNING。
 */
@Repository
public class PipelineJobStore {

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";
    /** 进程重启中断的运行残留标记（启动恢复写入，允许重跑）。 */
    public static final String INTERRUPTED_BY_RESTART = "interrupted by restart";

    private final JdbcTemplate jdbc;

    public PipelineJobStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单次任务运行记录（job 历史表行）。 */
    public record PipelineJob(Long id, String jobName, LocalDate tradeDate, String status,
                              Instant startedAt, Instant finishedAt, Long durationMs,
                              String errorSummary) {
    }

    /**
     * 认领当日任务（幂等入口）。返回 false = 已 SUCCEEDED 且非强制 → 调用方跳过。
     * 并发安全：INSERT .. ON CONFLICT DO NOTHING 只有一个赢家；输家走
     * FAILED 条件 UPDATE（赢家已置 RUNNING）拿不到行 → 跳过。
     */
    public boolean claim(String jobName, LocalDate tradeDate, boolean forced) {
        if (forced) {
            jdbc.update("""
                    INSERT INTO pipeline_jobs (job_name, trade_date, status, started_at)
                    VALUES (?, ?, 'RUNNING', now())
                    ON CONFLICT (job_name, trade_date) DO UPDATE SET
                        status = 'RUNNING', started_at = now(),
                        finished_at = NULL, duration_ms = NULL, error_summary = NULL
                    """, jobName, Date.valueOf(tradeDate));
            return true;
        }
        int inserted = jdbc.update("""
                INSERT INTO pipeline_jobs (job_name, trade_date, status, started_at)
                VALUES (?, ?, 'RUNNING', now())
                ON CONFLICT (job_name, trade_date) DO NOTHING
                """, jobName, Date.valueOf(tradeDate));
        if (inserted > 0) {
            return true;
        }
        return jdbc.update("""
                UPDATE pipeline_jobs SET status = 'RUNNING', started_at = now(),
                        finished_at = NULL, duration_ms = NULL, error_summary = NULL
                WHERE job_name = ? AND trade_date = ? AND status = 'FAILED'
                """, jobName, Date.valueOf(tradeDate)) > 0;
    }

    public void succeed(String jobName, LocalDate tradeDate, long durationMs) {
        jdbc.update("""
                UPDATE pipeline_jobs SET status = 'SUCCEEDED', finished_at = now(),
                        duration_ms = ?, error_summary = NULL
                WHERE job_name = ? AND trade_date = ?
                """, durationMs, jobName, Date.valueOf(tradeDate));
    }

    public void fail(String jobName, LocalDate tradeDate, long durationMs, String errorSummary) {
        jdbc.update("""
                UPDATE pipeline_jobs SET status = 'FAILED', finished_at = now(),
                        duration_ms = ?, error_summary = ?
                WHERE job_name = ? AND trade_date = ?
                """, durationMs, errorSummary, jobName, Date.valueOf(tradeDate));
    }

    public Optional<PipelineJob> find(String jobName, LocalDate tradeDate) {
        return jdbc.query("""
                        SELECT id, job_name, trade_date, status, started_at, finished_at, duration_ms, error_summary
                        FROM pipeline_jobs WHERE job_name = ? AND trade_date = ?
                        """,
                (rs, i) -> new PipelineJob(rs.getLong(1), rs.getString(2),
                        rs.getDate(3).toLocalDate(), rs.getString(4),
                        toInstant(rs.getTimestamp(5)), toInstant(rs.getTimestamp(6)),
                        rs.getObject(7) == null ? null : rs.getLong(7), rs.getString(8)),
                jobName, Date.valueOf(tradeDate)).stream().findFirst();
    }

    /** job 运行历史（新在前，AC6：任务名/交易日/状态/耗时/错误摘要）。 */
    public List<PipelineJob> recent(int limit) {
        return jdbc.query("""
                        SELECT id, job_name, trade_date, status, started_at, finished_at, duration_ms, error_summary
                        FROM pipeline_jobs ORDER BY trade_date DESC, id DESC LIMIT ?
                        """,
                (rs, i) -> new PipelineJob(rs.getLong(1), rs.getString(2),
                        rs.getDate(3).toLocalDate(), rs.getString(4),
                        toInstant(rs.getTimestamp(5)), toInstant(rs.getTimestamp(6)),
                        rs.getObject(7) == null ? null : rs.getLong(7), rs.getString(8)),
                Math.max(1, limit));
    }

    /**
     * 启动恢复（AC2）：进程崩溃残留的 RUNNING 行标记 FAILED
     * （error_summary = interrupted by restart），使调度可续跑当日未完成任务。
     */
    public int markInterruptedRunningFailed() {
        return jdbc.update("""
                UPDATE pipeline_jobs SET status = 'FAILED', finished_at = now(), error_summary = ?
                WHERE status = 'RUNNING'
                """, INTERRUPTED_BY_RESTART);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
