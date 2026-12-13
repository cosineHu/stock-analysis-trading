package com.cosine.stock.infrastructure.storage.pipeline;

import org.springframework.jdbc.core.JdbcTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * pipeline_jobs 访问（票15）。复合唯一键 (job_name, trade_date) = 幂等键（§12.5），
 * 不适配 Spring Data @Id 模型，用 JdbcTemplate upsert 实现。
 *
 * <p>状态机：claim（RUNNING）→ succeed / fail。claim 的非强制路径：
 * 不存在 → 插入 RUNNING（首个执行者）；已 SUCCEEDED/RUNNING → 拒绝；
 * FAILED（上次失败/被重启中断）→ 允许重置续跑。强制路径（admin 手动重跑）
 * 可重置终态，但不能覆盖仍在执行的 RUNNING 行。
 */
@Repository
public class PipelineJobStore {

    private static final Logger log = LoggerFactory.getLogger(PipelineJobStore.class);

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";
    /** 进程重启中断的运行残留标记（启动恢复写入，允许重跑）。 */
    public static final String INTERRUPTED_BY_RESTART = "interrupted by restart";
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(30);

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
     * 认领当日任务（幂等入口）。false 表示同键任务已 RUNNING/SUCCEEDED。
     * 并发安全：INSERT .. ON CONFLICT DO NOTHING 只有一个赢家；输家走
     * FAILED 条件 UPDATE（赢家已置 RUNNING）拿不到行 → 跳过。
     */
    public boolean claim(String jobName, LocalDate tradeDate, boolean forced) {
        if (forced) {
            return jdbc.update("""
                    INSERT INTO pipeline_jobs (job_name, trade_date, status, started_at, heartbeat_at)
                    VALUES (?, ?, 'RUNNING', now(), now())
                    ON CONFLICT (job_name, trade_date) DO UPDATE SET
                        status = 'RUNNING', started_at = now(), heartbeat_at = now(),
                        finished_at = NULL, duration_ms = NULL, error_summary = NULL
                    WHERE pipeline_jobs.status <> 'RUNNING'
                    """, jobName, Date.valueOf(tradeDate)) > 0;
        }
        int inserted = jdbc.update("""
                INSERT INTO pipeline_jobs (job_name, trade_date, status, started_at, heartbeat_at)
                VALUES (?, ?, 'RUNNING', now(), now())
                ON CONFLICT (job_name, trade_date) DO NOTHING
                """, jobName, Date.valueOf(tradeDate));
        if (inserted > 0) {
            return true;
        }
        return jdbc.update("""
                UPDATE pipeline_jobs SET status = 'RUNNING', started_at = now(), heartbeat_at = now(),
                        finished_at = NULL, duration_ms = NULL, error_summary = NULL
                WHERE job_name = ? AND trade_date = ? AND status = 'FAILED'
                """, jobName, Date.valueOf(tradeDate)) > 0;
    }

    /** Periodic lease renewal for any long-running job using this store. */
    public LeaseHeartbeat startHeartbeat(String jobName, LocalDate tradeDate, Duration interval) {
        long periodMillis = Math.max(1_000L, interval.toMillis());
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "pipeline-lease-" + jobName);
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleAtFixedRate(() -> {
            try {
                if (!heartbeat(jobName, tradeDate)) {
                    log.warn("pipeline lease row is no longer RUNNING: {} on {}", jobName, tradeDate);
                }
            } catch (RuntimeException e) {
                log.warn("pipeline lease heartbeat failed for {} on {}: {}",
                        jobName, tradeDate, e.getMessage());
            }
        }, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
        return new LeaseHeartbeat(executor);
    }

    public static final class LeaseHeartbeat implements AutoCloseable {
        private final ScheduledExecutorService executor;

        private LeaseHeartbeat(ScheduledExecutorService executor) {
            this.executor = executor;
        }

        @Override
        public void close() {
            executor.shutdownNow();
        }
    }

    /** Renew the RUNNING lease while its pipeline is active. */
    public boolean heartbeat(String jobName, LocalDate tradeDate) {
        return jdbc.update("""
                UPDATE pipeline_jobs SET heartbeat_at = now()
                WHERE job_name = ? AND trade_date = ? AND status = 'RUNNING'
                """, jobName, Date.valueOf(tradeDate)) > 0;
    }

    public void succeed(String jobName, LocalDate tradeDate, long durationMs) {
        jdbc.update("""
                UPDATE pipeline_jobs SET status = 'SUCCEEDED', finished_at = now(), heartbeat_at = NULL,
                        duration_ms = ?, error_summary = NULL
                WHERE job_name = ? AND trade_date = ?
                """, durationMs, jobName, Date.valueOf(tradeDate));
    }

    public void fail(String jobName, LocalDate tradeDate, long durationMs, String errorSummary) {
        jdbc.update("""
                UPDATE pipeline_jobs SET status = 'FAILED', finished_at = now(), heartbeat_at = NULL,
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
     * 启动恢复：仅把 lease 超时的 RUNNING 行标记 FAILED，避免另一实例重启时
     * 误中断仍在工作的任务。heartbeat 缺席的旧版本行回退到 started_at 判定。
     */
    public int markInterruptedRunningFailed(Duration leaseTimeout) {
        return jdbc.update("""
                UPDATE pipeline_jobs SET status = 'FAILED', finished_at = now(), heartbeat_at = NULL,
                        error_summary = ?
                WHERE status = 'RUNNING'
                  AND COALESCE(heartbeat_at, started_at) < now() - (? * INTERVAL '1 millisecond')
                """, INTERRUPTED_BY_RESTART, leaseTimeout.toMillis());
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
