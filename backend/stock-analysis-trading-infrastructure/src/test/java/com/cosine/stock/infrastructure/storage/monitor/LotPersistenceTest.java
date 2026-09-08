package com.cosine.stock.infrastructure.storage.monitor;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M3-08 S3：lots 单表持久化缝——
 * insert RETURNING 生成 BIGSERIAL id、全列往返（NUMERIC → BigDecimal / DATE 可空）、
 * update 保留 created_at 仅改业务列 + updated_at、用户隔离谓词（跨用户 id 不可见/
 * 删除 0 行）、per-user 计数、引擎全量扫描面 lotsForAllUsers 排序（user_id, id）。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class LotPersistenceTest extends AbstractPersistenceTest {

    @Autowired
    JdbcTemplate jdbc;

    LotRepository repository;

    @BeforeEach
    void setUp() {
        // 纯 JdbcTemplate store 手工装配（WatchlistPersistenceTest 同款切片约束）
        repository = new LotRepository(jdbc);
    }

    @Test
    void insertReturnsGeneratedIdAndRoundTripsAllColumns() {
        long id = repository.insert(42L, "600519.SH", new BigDecimal("100"),
                new BigDecimal("1500.50"), LocalDate.of(2026, 7, 1),
                new BigDecimal("20"), new BigDecimal("10"),
                LocalDate.of(2026, 12, 31), 3);

        LotRepository.LotRow row = repository.lot(42L, id).orElseThrow();
        assertThat(row.id()).isEqualTo(id);
        assertThat(row.userId()).isEqualTo(42L);
        assertThat(row.symbol()).isEqualTo("600519.SH");
        assertThat(row.qty()).isEqualByComparingTo("100");
        assertThat(row.costPrice()).isEqualByComparingTo("1500.50");
        assertThat(row.buyDate()).isEqualTo(LocalDate.of(2026, 7, 1));
        assertThat(row.targetPct()).isEqualByComparingTo("20");
        assertThat(row.stopPct()).isEqualByComparingTo("10");
        assertThat(row.remindDate()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(row.leadDays()).isEqualTo(3);
        assertThat(row.createdAt()).isNotNull();
        assertThat(row.updatedAt()).isNotNull();

        // 可空日期面：buy_date/remind_date 为 NULL 的批次如实往返（不补零）
        long bare = repository.insert(42L, "000001.SZ", new BigDecimal("200"),
                new BigDecimal("10"), null, BigDecimal.ZERO, BigDecimal.ZERO, null, 1);
        LotRepository.LotRow bareRow = repository.lot(42L, bare).orElseThrow();
        assertThat(bareRow.buyDate()).isNull();
        assertThat(bareRow.remindDate()).isNull();
    }

    @Test
    void updateKeepsCreatedAtAndTouchesBusinessColumnsOnly() {
        long id = repository.insert(42L, "600519.SH", new BigDecimal("100"),
                new BigDecimal("1500"), LocalDate.of(2026, 7, 1),
                new BigDecimal("20"), new BigDecimal("10"), null, 1);
        var before = repository.lot(42L, id).orElseThrow();

        int updated = repository.update(42L, id, "600519.SH", new BigDecimal("300"),
                new BigDecimal("1600"), LocalDate.of(2026, 7, 2),
                new BigDecimal("30"), new BigDecimal("5"),
                LocalDate.of(2026, 11, 30), 7);
        assertThat(updated).isEqualTo(1);

        LotRepository.LotRow after = repository.lot(42L, id).orElseThrow();
        assertThat(after.qty()).isEqualByComparingTo("300");
        assertThat(after.costPrice()).isEqualByComparingTo("1600");
        assertThat(after.remindDate()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(after.leadDays()).isEqualTo(7);
        assertThat(after.createdAt()).isEqualTo(before.createdAt());   // 建行值保留（upsert 语义）
        assertThat(after.updatedAt()).isAfterOrEqualTo(before.updatedAt());
    }

    @Test
    void userIdPredicateIsolatesAllReadsAndDeletes() {
        long id = repository.insert(42L, "600519.SH", new BigDecimal("100"),
                new BigDecimal("1500"), null, new BigDecimal("20"), new BigDecimal("10"), null, 1);

        // 他人 id 不可见（单查/列表/计数），删除 0 行
        assertThat(repository.lot(43L, id)).isEmpty();
        assertThat(repository.lots(43L)).isEmpty();
        assertThat(repository.count(43L)).isZero();
        assertThat(repository.delete(43L, id)).isZero();
        assertThat(repository.lot(42L, id)).isPresent();

        // 本人删除命中
        assertThat(repository.delete(42L, id)).isEqualTo(1);
        assertThat(repository.delete(42L, id)).isZero();   // 幂等（0 行）
    }

    @Test
    void lotsForAllUsersGroupsByUserThenIdForEngineScan() {
        long a1 = repository.insert(43L, "000001.SZ", new BigDecimal("1"),
                new BigDecimal("10"), null, new BigDecimal("10"), new BigDecimal("5"), null, 1);
        long b1 = repository.insert(44L, "600519.SH", new BigDecimal("2"),
                new BigDecimal("20"), null, new BigDecimal("10"), new BigDecimal("5"), null, 1);
        long a2 = repository.insert(43L, "300001.SZ", new BigDecimal("3"),
                new BigDecimal("30"), null, new BigDecimal("10"), new BigDecimal("5"), null, 1);

        List<LotRepository.LotRow> all = repository.lotsForAllUsers();
        assertThat(all).extracting(LotRepository.LotRow::id)
                .containsExactly(a1, a2, b1);   // user_id 升序分组稳定，组内 id 升序
        // 本人列表序 = id 升序（TSP load_all 文件名序投影）
        assertThat(repository.lots(43L)).extracting(LotRepository.LotRow::id)
                .containsExactly(a1, a2);
    }
}
