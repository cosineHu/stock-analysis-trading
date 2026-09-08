package com.cosine.stock.infrastructure.storage.track;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * track 三表持久化缝（票 M4-09，V16）：注册 CRUD 用户隔离（跨用户 id 不可见/
 * 不可改删）、逐日记账幂等键 (registration_id, trade_date) 的 upsert 覆盖语义
 * （同日重跑不重复记账、修复覆盖当日点）、signals 同日替换不重复、注销级联删
 * 三表、保留窗口 deleteBefore、purgeAll 无条件出清。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class TrackRepositoryPersistenceTest extends AbstractPersistenceTest {

    static final LocalDate D1 = LocalDate.of(2026, 8, 3);
    static final LocalDate D2 = LocalDate.of(2026, 8, 4);

    @Autowired
    JdbcTemplate jdbc;

    TrackRepository repository;

    @BeforeEach
    void setUp() {
        // 纯 JdbcTemplate store 手工装配（WatchlistPersistenceTest 同款：@DataJdbcTest
        // 切片不扫 @Component/@Repository 注解类）
        repository = new TrackRepository(jdbc);
        jdbc.update("DELETE FROM track_signals");
        jdbc.update("DELETE FROM track_daily_runs");
        jdbc.update("DELETE FROM track_registrations");
    }

    @Test
    void insertAndFindAreUserIsolated() {
        long mine = repository.insert(42L, "ma_golden_cross", "{\"entry_strategies\":[\"ma_golden_cross\"]}");
        long other = repository.insert(43L, "ma_golden_cross", "{\"symbols\":[\"600519.SH\"]}");

        assertThat(repository.find(42L, mine)).isPresent();
        assertThat(repository.find(42L, mine).orElseThrow().strategyRef()).isEqualTo("ma_golden_cross");
        assertThat(repository.find(42L, mine).orElseThrow().status()).isEqualTo("ACTIVE");
        // 跨用户 id 不可见（读）
        assertThat(repository.find(43L, mine)).isEmpty();
        assertThat(repository.find(42L, other)).isEmpty();
        // 列表隔离
        assertThat(repository.list(42L)).hasSize(1);
        assertThat(repository.list(43L)).hasSize(1);
        // 引擎面不受用户维度限制
        assertThat(repository.findById(other)).isPresent();
        assertThat(repository.activeForAllUsers()).hasSize(2);
    }

    @Test
    void updateStatusAndDeleteCarryUserPredicate() {
        long mine = repository.insert(42L, "ma_golden_cross", "{}");
        long other = repository.insert(43L, "ma_golden_cross", "{}");

        // 跨用户启停/删除被谓词拒绝（0 行）
        assertThat(repository.updateStatus(43L, mine, "PAUSED")).isZero();
        assertThat(repository.find(42L, mine).orElseThrow().status()).isEqualTo("ACTIVE");
        assertThat(repository.delete(43L, mine)).isZero();
        assertThat(repository.find(42L, mine)).isPresent();

        // 本人启停 + 注销级联
        assertThat(repository.updateStatus(42L, mine, "PAUSED")).isEqualTo(1);
        assertThat(repository.activeForAllUsers()).hasSize(1);   // PAUSED 不在引擎扫描面
        saveDay(mine, D1, "{\"value\":1000000.0}", "[]");
        assertThat(repository.delete(42L, mine)).isEqualTo(1);
        assertThat(repository.find(42L, mine)).isEmpty();
        assertThat(repository.countRuns(mine)).isZero();   // 记账随注销级联删除
        assertThat(repository.findById(other)).isPresent();   // 他人注册不受影响
    }

    @Test
    void saveDailyRunUpsertsDayAndReplacesSignals() {
        long reg = repository.insert(42L, "ma_golden_cross", "{}");

        saveDay(reg, D1, "{\"value\":1000000.0}", "[{\"symbol\":\"600519.SH\"}]",
                new TrackRepository.SignalInsert("600519.SH", "BUY", "{\"price\":1500.0}"));
        assertThat(repository.countRuns(reg)).isEqualTo(1);
        assertThat(repository.countSignals(reg)).isEqualTo(1);

        // 同交易日重跑：不新增记账行（幂等键），净值/持仓覆盖为修复值
        saveDay(reg, D1, "{\"value\":1002000.0}", "[{\"symbol\":\"000001.SZ\"}]",
                new TrackRepository.SignalInsert("000001.SZ", "SELL", "{\"price\":12.0}"));
        assertThat(repository.countRuns(reg)).isEqualTo(1);
        assertThat(repository.countSignals(reg)).isEqualTo(1);   // 信号同日替换不叠加
        TrackRepository.DailyRunRow run = repository.latestRun(reg).orElseThrow();
        assertThat(run.tradeDate()).isEqualTo(D1);
        assertThat(run.equityJson()).contains("1002000.0");
        assertThat(run.positionsJson()).contains("000001.SZ");
        assertThat(repository.signals(reg, null, null, 10))
                .singleElement()
                .satisfies(s -> {
                    assertThat(s.symbol()).isEqualTo("000001.SZ");
                    assertThat(s.direction()).isEqualTo("SELL");
                });

        // 次交易日追加：新行（逐日追加一日语义）
        saveDay(reg, D2, "{\"value\":1005000.0}", "[]");
        assertThat(repository.countRuns(reg)).isEqualTo(2);
        assertThat(repository.latestRun(reg).orElseThrow().tradeDate()).isEqualTo(D2);
        assertThat(repository.runs(reg, null, null)).extracting(TrackRepository.DailyRunRow::tradeDate)
                .containsExactly(D1, D2);   // 升序
        // 区间过滤
        assertThat(repository.runs(reg, D2, D2)).extracting(TrackRepository.DailyRunRow::tradeDate)
                .containsExactly(D2);
    }

    @Test
    void retentionAndPurgePathsClearTables() {
        long reg = repository.insert(42L, "ma_golden_cross", "{}");
        LocalDate old = D1.minusDays(400);
        saveDay(reg, old, "{\"value\":1.0}", "[]",
                new TrackRepository.SignalInsert("600519.SH", "BUY", "{}"));
        saveDay(reg, D1, "{\"value\":2.0}", "[]");

        // 保留窗口：超期行删除、窗内保留
        assertThat(repository.deleteRunsBefore(D1.minusDays(365))).isEqualTo(1);
        assertThat(repository.deleteSignalsBefore(D1.minusDays(365))).isEqualTo(1);
        assertThat(repository.countRuns(reg)).isEqualTo(1);
        assertThat(repository.countSignals(reg)).isZero();

        // 无条件出清：三表全清（表面；本域无内存态，TrackPipelineListener javadoc 声明）
        assertThat(repository.purgeAll()).isGreaterThanOrEqualTo(2);   // 注册 + 记账行
        assertThat(repository.list(42L)).isEmpty();
        assertThat(repository.countRuns(reg)).isZero();
    }

    private void saveDay(long registrationId, LocalDate date, String equity, String positions,
                         TrackRepository.SignalInsert... signals) {
        repository.saveDailyRun(registrationId, date, equity, positions, List.of(signals));
    }
}
