package com.cosine.stock.infrastructure.storage.mining;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * mining_runs 索引表持久化缝（票 M4.5-02，V20）：注册/查询用户隔离（跨用户
 * 不可见/不可改）、分页 created_at DESC、终态迁移白名单 fail-closed（终态无出边，
 * 非法迁移 IllegalArgumentException）、signature 去重「未终态才算占用」、结果
 * 回写 jsonb 往返、启动恢复（queued/running/cancelling → interrupted，终态不动，
 * 全量/按用户两面 + MiningRunIndexStartupRecovery 接线）。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class MiningRunIndexRepositoryPersistenceTest extends AbstractPersistenceTest {

    static final String REQUEST_JSON =
            "{\"factor_names\":[\"mom_20d\"],\"strategies\":[\"ma_golden_cross\"],\"budget\":\"balanced\"}";
    // 50 位基签名 + 测试后缀（≤14 位）不越 varchar(64)；jsonb ::text 读回为 PG 规范形
    // （键按长度序、": " 分隔）——对象断言用 contains，数组断言可等值
    static final String SIG = "a".repeat(50);

    @Autowired
    JdbcTemplate jdbc;

    MiningRunIndexRepository repository;

    @BeforeEach
    void setUp() {
        // 纯 JdbcTemplate store 手工装配（TrackRepositoryPersistenceTest 同款：
        // @DataJdbcTest 切片不扫 @Component/@Repository 注解类）
        repository = new MiningRunIndexRepository(jdbc);
        jdbc.update("DELETE FROM mining_runs");
    }

    @Test
    void insertAndFindAreUserIsolated() {
        repository.insert("run-mine", 42L, "manual", SIG, REQUEST_JSON);
        repository.insert("run-other", 43L, "auto", SIG, REQUEST_JSON);

        var mine = repository.findByUserAndRun(42L, "run-mine").orElseThrow();
        assertThat(mine.status()).isEqualTo("queued");   // 注册即排队
        assertThat(mine.source()).isEqualTo("manual");
        assertThat(mine.signature()).isEqualTo(SIG);
        assertThat(mine.requestJson()).contains("\"factor_names\"", "mom_20d", "balanced");   // jsonb 往返（规范形）
        assertThat(mine.summaryJson()).isNull();   // 未完成即 null（降级点亮，不补零）
        assertThat(mine.artifactPathsJson()).isNull();
        assertThat(mine.createdAt()).isNotNull();
        assertThat(mine.updatedAt()).isNotNull();

        // 跨用户不可见（读授权面）
        assertThat(repository.findByUserAndRun(43L, "run-mine")).isEmpty();
        assertThat(repository.findByUserAndRun(42L, "run-other")).isEmpty();
        assertThat(repository.findByUserAndRun(42L, "missing")).isEmpty();

        // 列表隔离
        assertThat(repository.findByUser(42L, 0, 10)).extracting(MiningRunIndexRepository.MiningRunRow::runId)
                .containsExactly("run-mine");
        assertThat(repository.findByUser(43L, 0, 10)).extracting(MiningRunIndexRepository.MiningRunRow::runId)
                .containsExactly("run-other");
    }

    @Test
    void findByUserPaginatesNewestFirst() {
        for (int i = 1; i <= 3; i++) {
            repository.insert("run-" + i, 42L, "manual", SIG + i, REQUEST_JSON);
            // created_at 同刻写入可能并列——显式盖章保证严格时序（run_id 为同刻稳定次序）
            jdbc.update("UPDATE mining_runs SET created_at = ? WHERE run_id = ?",
                    Timestamp.from(Instant.parse("2026-09-0" + i + "T10:00:00Z")), "run-" + i);
        }

        assertThat(repository.findByUser(42L, 0, 2)).extracting(MiningRunIndexRepository.MiningRunRow::runId)
                .containsExactly("run-3", "run-2");   // 最新在前
        assertThat(repository.findByUser(42L, 1, 2)).extracting(MiningRunIndexRepository.MiningRunRow::runId)
                .containsExactly("run-1");   // 第二页收尾
        assertThat(repository.findByUser(42L, 5, 2)).isEmpty();   // 越界页空
        assertThat(repository.findByUser(43L, 0, 10)).isEmpty();   // 用户谓词
    }

    @Test
    void updateStatusFollowsTransitionWhitelist() {
        repository.insert("run-flow", 42L, "manual", SIG, REQUEST_JSON);

        // queued → succeeded 直达被拒（fail-closed：须先经 running）
        assertThatThrownBy(() -> repository.updateStatus(42L, "run-flow", "succeeded"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(repository.findByUserAndRun(42L, "run-flow").orElseThrow().status())
                .isEqualTo("queued");   // 非法迁移不落库

        // 正常链：queued → running → cancelling → cancelled
        assertThat(repository.updateStatus(42L, "run-flow", "running")).isEqualTo(1);
        assertThat(repository.updateStatus(42L, "run-flow", "cancelling")).isEqualTo(1);
        assertThat(repository.updateStatus(42L, "run-flow", "cancelled")).isEqualTo(1);
        assertThat(repository.findByUserAndRun(42L, "run-flow").orElseThrow().status())
                .isEqualTo("cancelled");

        // 终态无出边：cancelled → running 抛（状态机不复活）
        assertThatThrownBy(() -> repository.updateStatus(42L, "run-flow", "running"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cancelled -> running");
        assertThat(repository.findByUserAndRun(42L, "run-flow").orElseThrow().status())
                .isEqualTo("cancelled");

        // 未知目标态同样 fail-closed
        repository.insert("run-x", 42L, "manual", SIG + "x", REQUEST_JSON);
        assertThatThrownBy(() -> repository.updateStatus(42L, "run-x", "bogus"))
                .isInstanceOf(IllegalArgumentException.class);

        // 取消撞收尾的竞态边（TSP mining_jobs.py:70-71）：cancelling → succeeded /
        // succeeded_with_budget_exhausted 必须可达（审查 B1——拒绝会让 run 卡死
        // cancelling 占用签名去重面）
        repository.insert("run-race", 42L, "manual", SIG + "r", REQUEST_JSON);
        assertThat(repository.updateStatus(42L, "run-race", "running")).isEqualTo(1);
        assertThat(repository.updateStatus(42L, "run-race", "cancelling")).isEqualTo(1);
        assertThat(repository.updateStatus(42L, "run-race", "succeeded")).isEqualTo(1);
        assertThat(repository.findByUserAndRun(42L, "run-race").orElseThrow().status())
                .isEqualTo("succeeded");
        // running → skipped_prerequisite（TSP mining_jobs.py:65 前置缺失边）
        repository.insert("run-skip", 42L, "manual", SIG + "s", REQUEST_JSON);
        assertThat(repository.updateStatus(42L, "run-skip", "running")).isEqualTo(1);
        assertThat(repository.updateStatus(42L, "run-skip", "skipped_prerequisite")).isEqualTo(1);
    }

    @Test
    void crossUserIllegalTargetIsZeroRowsNotIllegalArgument() {
        // 先隔离后白名单：跨用户 + 非法目标态 → 0 行（不泄露「状态非法」，审查 N3）
        repository.insert("run-iso", 42L, "manual", SIG, REQUEST_JSON);
        assertThat(repository.updateStatus(43L, "run-iso", "bogus")).isZero();
        assertThat(repository.findByUserAndRun(42L, "run-iso").orElseThrow().status())
                .isEqualTo("queued");
    }

    @Test
    void updateStatusCarriesUserPredicate() {
        repository.insert("run-mine", 42L, "manual", SIG, REQUEST_JSON);

        // 跨用户迁移被谓词拒绝：0 行且不抛（不泄漏存在性，先于白名单校验）
        assertThat(repository.updateStatus(43L, "run-mine", "running")).isZero();
        assertThat(repository.findByUserAndRun(42L, "run-mine").orElseThrow().status())
                .isEqualTo("queued");
        assertThat(repository.updateStatus(42L, "missing", "running")).isZero();

        // 本人正常迁移
        assertThat(repository.updateStatus(42L, "run-mine", "running")).isEqualTo(1);
    }

    @Test
    void activeSignatureDedupIgnoresTerminalRuns() {
        repository.insert("run-a", 42L, "manual", SIG, REQUEST_JSON);

        // queued 占用
        assertThat(runIdOf(repository.findActiveBySignature(42L, SIG))).isEqualTo("run-a");
        assertThat(repository.updateStatus(42L, "run-a", "running")).isEqualTo(1);
        // running 占用
        assertThat(repository.findActiveBySignature(42L, SIG)).isPresent();
        assertThat(repository.updateStatus(42L, "run-a", "cancelling")).isEqualTo(1);
        // cancelling 仍占用
        assertThat(repository.findActiveBySignature(42L, SIG)).isPresent();

        // 终态释放占用（同参可重提交/force 重跑）
        assertThat(repository.updateStatus(42L, "run-a", "cancelled")).isEqualTo(1);
        assertThat(repository.findActiveBySignature(42L, SIG)).isEmpty();

        // 重提交后新行占用；用户谓词面：他人同签名不可见
        repository.insert("run-b", 42L, "manual", SIG, REQUEST_JSON);
        assertThat(runIdOf(repository.findActiveBySignature(42L, SIG))).isEqualTo("run-b");
        assertThat(repository.findActiveBySignature(43L, SIG)).isEmpty();
    }

    @Test
    void summaryAndArtifactPathsRoundTrip() {
        repository.insert("run-mine", 42L, "manual", SIG, REQUEST_JSON);
        repository.insert("run-other", 43L, "manual", SIG, REQUEST_JSON);

        String summary = "{\"candidate_count\":2,\"elapsed_ms\":1234}";
        String artifacts = "[\"research/mining/runs/run-mine/result.json\"]";
        assertThat(repository.updateSummary(42L, "run-mine", summary)).isEqualTo(1);
        assertThat(repository.updateArtifactPaths(42L, "run-mine", artifacts)).isEqualTo(1);

        var mine = repository.findByUserAndRun(42L, "run-mine").orElseThrow();
        assertThat(mine.summaryJson())
                .contains("\"candidate_count\": 2", "\"elapsed_ms\": 1234");   // jsonb 往返（规范形）
        assertThat(mine.artifactPathsJson()).isEqualTo(artifacts);   // 数组无键重排，可等值

        // 跨用户回写被谓词拒绝（0 行，他人行不动）
        assertThat(repository.updateSummary(43L, "run-mine", "{\"x\":1}")).isZero();
        assertThat(repository.updateArtifactPaths(43L, "run-mine", "[]")).isZero();
        assertThat(repository.findByUserAndRun(43L, "run-other").orElseThrow().summaryJson())
                .isNull();
    }

    @Test
    void startupRecoveryMarksActiveRunsInterrupted() {
        seedRun("run-q", 42L, "queued");
        seedRun("run-r", 42L, "running");
        seedRun("run-c", 43L, "cancelling");
        seedRun("run-done", 43L, "cancelled");   // 终态不动

        // 恢复组件接线（ApplicationReadyEvent 入口直调——@DataJdbcTest 不发启动事件）
        new MiningRunIndexStartupRecovery(repository).recoverOnStartup();

        assertThat(repository.findByUserAndRun(42L, "run-q").orElseThrow().status())
                .isEqualTo("interrupted");
        assertThat(repository.findByUserAndRun(42L, "run-r").orElseThrow().status())
                .isEqualTo("interrupted");
        assertThat(repository.findByUserAndRun(43L, "run-c").orElseThrow().status())
                .isEqualTo("interrupted");
        assertThat(repository.findByUserAndRun(43L, "run-done").orElseThrow().status())
                .isEqualTo("cancelled");   // 终态不受恢复波及

        // 幂等：interrupted 已终态，重扫零迁移
        assertThat(repository.markAllInterrupted()).isZero();
    }

    @Test
    void markInterruptedByUserSweepsOnlyThatUser() {
        seedRun("run-mine", 42L, "queued");
        seedRun("run-mine2", 42L, "running");
        seedRun("run-other", 43L, "running");

        assertThat(repository.markInterruptedByUser(42L)).isEqualTo(2);
        assertThat(repository.findByUserAndRun(42L, "run-mine").orElseThrow().status())
                .isEqualTo("interrupted");
        assertThat(repository.findByUserAndRun(42L, "run-mine2").orElseThrow().status())
                .isEqualTo("interrupted");
        assertThat(repository.findByUserAndRun(43L, "run-other").orElseThrow().status())
                .isEqualTo("running");   // 他人不受波及

        // 全量面收尾（跨用户兜底）
        assertThat(repository.markAllInterrupted()).isEqualTo(1);
        assertThat(repository.findByUserAndRun(43L, "run-other").orElseThrow().status())
                .isEqualTo("interrupted");
    }

    private void seedRun(String runId, long userId, String status) {
        repository.insert(runId, userId, "manual", SIG + runId, REQUEST_JSON);
        if (!"queued".equals(status)) {
            jdbc.update("UPDATE mining_runs SET status = ? WHERE run_id = ?", status, runId);
        }
    }

    private static String runIdOf(Optional<MiningRunIndexRepository.MiningRunRow> row) {
        return row.orElseThrow().runId();
    }
}
