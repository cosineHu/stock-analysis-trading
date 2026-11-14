package com.cosine.stock.infrastructure.storage.hotness;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * fuyao_hot_snapshots 持久化缝（票 M4-08，V19）：主键 (snapshot_date, board,
 * symbol) 的幂等 upsert 覆盖语义（同日重拉不重复累积、最新排名胜出）、榜型
 * 维度隔离（hot/skyrocket 不互替）、排名点区间读路径（date/symbol 升序）、
 * 保留窗口 deleteBefore。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class FuyaoHotSnapshotRepositoryPersistenceTest extends AbstractPersistenceTest {

    static final LocalDate D1 = LocalDate.of(2026, 9, 1);
    static final LocalDate D2 = LocalDate.of(2026, 9, 2);
    static final LocalDate D3 = LocalDate.of(2026, 9, 3);

    @Autowired
    JdbcTemplate jdbc;

    FuyaoHotSnapshotRepository repository;

    @BeforeEach
    void setUp() {
        // 纯 JdbcTemplate store 手工装配（@DataJdbcTest 切片不扫 @Repository，
        // TrackRepositoryPersistenceTest 同款）
        repository = new FuyaoHotSnapshotRepository(jdbc);
        jdbc.update("DELETE FROM fuyao_hot_snapshots");
    }

    @Test
    void sameDayRepullUpsertsIdempotently() {
        repository.upsertBatch(D1, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 1, 9800.5),
                new FuyaoHotSnapshotRepository.SnapshotInsert("000001.SZ", 2, 8100.0)));
        assertThat(repository.count("hot", D1)).isEqualTo(2);

        // 同日重拉：行数不增长（幂等不重复累积），排名覆盖为最新值
        repository.upsertBatch(D1, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 3, 9100.0),
                new FuyaoHotSnapshotRepository.SnapshotInsert("300750.SZ", 5, 1200.0)));
        assertThat(repository.count("hot", D1)).isEqualTo(3);
        List<FuyaoHotSnapshotRepository.RankPoint> points =
                repository.rankPoints("hot", D1, D1);
        assertThat(points).extracting(FuyaoHotSnapshotRepository.RankPoint::symbol)
                .containsExactly("000001.SZ", "300750.SZ", "600519.SH");   // symbol 升序
        assertThat(point(points, "600519.SH", D1)).isEqualTo(3);   // 最新值胜出
        assertThat(point(points, "000001.SZ", D1)).isEqualTo(2);   // 未重拉行不受影响
    }

    @Test
    void boardDimensionIsolatesHotFromSkyrocket() {
        repository.upsertBatch(D1, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 1, 9800.5)));
        // 同日同 symbol 不同榜型 = 不同快照行（两榜排名逻辑不同，不得互替）
        repository.upsertBatch(D1, "skyrocket", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 7, 100.0)));
        assertThat(repository.count("hot", D1)).isEqualTo(1);
        assertThat(repository.count("skyrocket", D1)).isEqualTo(1);
        assertThat(repository.count(null, D1)).isEqualTo(2);
        assertThat(point(repository.rankPoints("hot", null, null), "600519.SH", D1))
                .isEqualTo(1);
        assertThat(point(repository.rankPoints("skyrocket", null, null), "600519.SH", D1))
                .isEqualTo(7);
    }

    @Test
    void heatNullIsPreservedNotZeroFilled() {
        repository.upsertBatch(D2, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("000001.SZ", 4, null)));
        Double heat = jdbc.queryForObject(
                "SELECT heat FROM fuyao_hot_snapshots WHERE symbol = ? AND snapshot_date = ?",
                Double.class, "000001.SZ", Date.valueOf(D2));
        assertThat(heat).isNull();   // null = 未披露原样保留（禁止补零）
    }

    @Test
    void rankPointsRangeFilterAndOrdering() {
        repository.upsertBatch(D1, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 5, 1.0)));
        repository.upsertBatch(D2, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("000001.SZ", 2, 1.0),
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 3, 1.0)));
        repository.upsertBatch(D3, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 1, 1.0)));

        List<FuyaoHotSnapshotRepository.RankPoint> all =
                repository.rankPoints("hot", null, null);
        assertThat(all).hasSize(4);
        // date 升序、date 内 symbol 升序
        assertThat(all).extracting(p -> p.date().toString() + "/" + p.symbol())
                .containsExactly("2026-09-01/600519.SH", "2026-09-02/000001.SZ",
                        "2026-09-02/600519.SH", "2026-09-03/600519.SH");

        assertThat(repository.rankPoints("hot", D2, D2))
                .extracting(FuyaoHotSnapshotRepository.RankPoint::symbol)
                .containsExactly("000001.SZ", "600519.SH");
        assertThat(repository.rankPoints("hot", D2, null))
                .hasSize(3);
        assertThat(repository.rankPoints("skyrocket", null, null)).isEmpty();
    }

    @Test
    void retentionWindowDeletesExpiredRows() {
        LocalDate old = D1.minusDays(400);
        repository.upsertBatch(old, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 9, 1.0)));
        repository.upsertBatch(D1, "hot", List.of(
                new FuyaoHotSnapshotRepository.SnapshotInsert("600519.SH", 1, 1.0)));

        assertThat(repository.deleteBefore(D1.minusDays(365))).isEqualTo(1);
        assertThat(repository.count("hot", old)).isZero();
        assertThat(repository.count("hot", D1)).isEqualTo(1);
    }

    private static int point(List<FuyaoHotSnapshotRepository.RankPoint> points,
                             String symbol, LocalDate date) {
        return points.stream().filter(p -> p.symbol().equals(symbol) && p.date().equals(date))
                .findFirst().orElseThrow().rank();
    }
}
