package com.cosine.stock.infrastructure.storage.pipeline;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;

import java.sql.Date;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 管道 job 存储缝测试（票15）：幂等键 UNIQUE(job_name, trade_date)、
 * 认领状态机（SUCCEEDED 拒绝 / FAILED 续跑 / forced 重置）、
 * 并发认领唯一赢家、启动恢复标 FAILED、快照 upsert。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class PipelineJobStoreTest extends AbstractPersistenceTest {

    static final LocalDate TODAY = LocalDate.of(2026, 9, 4);

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    javax.sql.DataSource dataSource;

    PipelineJobStore store() {
        return new PipelineJobStore(jdbc);
    }

    @Test
    void claimIsIdempotentPerTradeDateAndJob() {
        PipelineJobStore store = store();
        assertThat(store.claim("post-market", TODAY, false)).isTrue();     // 首个执行者

        store.succeed("post-market", TODAY, 1234L);

        // 同一交易日同任务重跑：非强制路径被拒（幂等键生效，无重复副作用）
        assertThat(store.claim("post-market", TODAY, false)).isFalse();
        PipelineJobStore.PipelineJob job = store.find("post-market", TODAY).orElseThrow();
        assertThat(job.status()).isEqualTo("SUCCEEDED");
        assertThat(job.durationMs()).isEqualTo(1234L);

        // 不同任务名 / 不同交易日互不影响
        assertThat(store.claim("pre-market", TODAY, false)).isTrue();
        assertThat(store.claim("post-market", TODAY.plusDays(1), false)).isTrue();
        assertThat(store.recent(10)).hasSize(3);
    }

    @Test
    void failedJobCanBeReclaimedForRerun() {
        PipelineJobStore store = store();
        assertThat(store.claim("post-market", TODAY, false)).isTrue();
        store.fail("post-market", TODAY, 88L, "step kline-sync failed: upstream 500");

        // 失败任务：非强制认领也允许续跑（「未完成任务续跑」）
        assertThat(store.claim("post-market", TODAY, false)).isTrue();
        assertThat(store.find("post-market", TODAY).orElseThrow().status()).isEqualTo("RUNNING");
    }

    @Test
    void runningClaimCannotBeStolenByForcedRerun() {
        PipelineJobStore store = store();
        assertThat(store.claim("post-market", TODAY, false)).isTrue();

        assertThat(store.claim("post-market", TODAY, true)).isFalse();
        assertThat(store.find("post-market", TODAY).orElseThrow().status()).isEqualTo("RUNNING");
    }

    @Test
    void forcedClaimResetsEvenSucceeded() {
        PipelineJobStore store = store();
        store.claim("post-market", TODAY, false);
        store.succeed("post-market", TODAY, 10L);

        assertThat(store.claim("post-market", TODAY, true)).isTrue();     // admin 手动重跑
        PipelineJobStore.PipelineJob job = store.find("post-market", TODAY).orElseThrow();
        assertThat(job.status()).isEqualTo("RUNNING");
        assertThat(job.errorSummary()).isNull();
        assertThat(job.durationMs()).isNull();
    }

    @Test
    void concurrentClaimsHaveSingleWinner() throws Exception {
        PipelineJobStore store = store();
        // 工作线程认领在其独立连接上提交（测试事务之外），用独立日期隔离并在结束后清理
        LocalDate day = TODAY.minusDays(30);
        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger wins = new AtomicInteger();
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (store.claim("post-market", day, false)) {
                        wins.incrementAndGet();
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
            // UNIQUE 幂等键：并发认领只有一个赢家、一行记录
            assertThat(wins.get()).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM pipeline_jobs WHERE job_name = 'post-market' AND trade_date = ?",
                    Integer.class, Date.valueOf(day))).isEqualTo(1);
        } finally {
            pool.shutdownNow();
            // 清理已提交的残留行（绕开测试事务回滚）
            try (var conn = dataSource.getConnection();
                 var stmt = conn.createStatement()) {
                stmt.execute("DELETE FROM pipeline_jobs WHERE trade_date = DATE '" + day + "'");
            }
        }
    }

    @Test
    void restartRecoveryMarksStaleRunningFailed() {
        PipelineJobStore store = store();
        // 崩溃残留：一行 RUNNING（不会由本进程收敛）
        jdbc.update("INSERT INTO pipeline_jobs (job_name, trade_date, status, started_at) "
                + "VALUES ('post-market', ?, 'RUNNING', now() - interval '10 minutes')", Date.valueOf(TODAY));

        int recovered = store.markInterruptedRunningFailed(Duration.ofMinutes(5));
        assertThat(recovered).isEqualTo(1);

        PipelineJobStore.PipelineJob job = store.find("post-market", TODAY).orElseThrow();
        assertThat(job.status()).isEqualTo("FAILED");
        assertThat(job.errorSummary()).isEqualTo(PipelineJobStore.INTERRUPTED_BY_RESTART);

        // 标记后可续跑（重启恢复闭环）
        assertThat(store.claim("post-market", TODAY, false)).isTrue();
    }

    @Test
    void heartbeatRenewsAnOldRunningLease() {
        PipelineJobStore store = store();
        store.claim("post-market", TODAY, false);
        jdbc.update("UPDATE pipeline_jobs SET started_at = now() - interval '1 hour', "
                + "heartbeat_at = now() - interval '1 hour' WHERE job_name = 'post-market' AND trade_date = ?",
                Date.valueOf(TODAY));

        assertThat(store.heartbeat("post-market", TODAY)).isTrue();
        assertThat(store.markInterruptedRunningFailed(Duration.ofMinutes(5))).isZero();
        assertThat(store.find("post-market", TODAY).orElseThrow().status()).isEqualTo("RUNNING");
    }

    @Test
    void restartRecoveryLeavesFreshRunningLeaseAlone() {
        PipelineJobStore store = store();
        jdbc.update("INSERT INTO pipeline_jobs (job_name, trade_date, status, started_at, heartbeat_at) "
                + "VALUES ('post-market', ?, 'RUNNING', now() - interval '1 hour', now())",
                Date.valueOf(TODAY));

        assertThat(store.markInterruptedRunningFailed(Duration.ofMinutes(5))).isZero();
        assertThat(store.find("post-market", TODAY).orElseThrow().status()).isEqualTo("RUNNING");
    }

    @Test
    void errorSummaryAndDurationKeptInHistory() {
        PipelineJobStore store = store();
        store.claim("post-market", TODAY, false);
        store.fail("post-market", TODAY, 4321L, "step adjustment-sync failed: no api key");

        PipelineJobStore.PipelineJob job = store.find("post-market", TODAY).orElseThrow();
        assertThat(job.status()).isEqualTo("FAILED");
        assertThat(job.durationMs()).isEqualTo(4321L);
        assertThat(job.errorSummary()).contains("adjustment-sync");

        List<PipelineJobStore.PipelineJob> history = store.recent(20);
        assertThat(history).isNotEmpty();
        assertThat(history.get(0).jobName()).isEqualTo("post-market");
        assertThat(history.get(0).tradeDate()).isEqualTo(TODAY);
    }

    @Test
    void qualitySnapshotUpsertKeepsOneRowPerDay() {
        DataQualitySnapshotStore store = new DataQualitySnapshotStore(jdbc);
        store.upsert(new DataQualitySnapshotStore.QualitySnapshot(
                TODAY, 500, 2500, 3, "{\"missing_symbols\":[\"688981.SH\"]}", null));
        // 同日重跑覆盖
        store.upsert(new DataQualitySnapshotStore.QualitySnapshot(
                TODAY, 0, 0, 0, "{\"missing_symbols\":[]}", null));

        DataQualitySnapshotStore.QualitySnapshot latest = store.findLatest().orElseThrow();
        assertThat(latest.tradeDate()).isEqualTo(TODAY);
        assertThat(latest.missingRateBps()).isZero();
        assertThat(latest.anomalyCount()).isZero();
        assertThat(latest.details()).contains("missing_symbols");
        assertThat(latest.createdAt()).isNotNull();
    }
}
