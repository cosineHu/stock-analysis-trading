package com.cosine.stock.infrastructure.storage.watchlist;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票 M3-01 S3：watchlist 三表持久化缝——
 * items 往返（BIGINT[] group_ids 聚合投影/数组序保持、sort 排序稳定性）、
 * UNIQUE(watchlist_id, symbol) 防重复加自选、UNIQUE(user_id, name) 分组唯一名、
 * watchlists get-or-create 幂等、array_remove 摘标签保序、用户隔离谓词。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class WatchlistPersistenceTest extends AbstractPersistenceTest {

    @Autowired
    JdbcTemplate jdbc;

    WatchlistRepository repository;

    @BeforeEach
    void setUp() {
        // 纯 JdbcTemplate store 手工装配（NotificationRouteStore 测试同款：@DataJdbcTest
        // 切片不扫 @Component/@Repository 注解类，只注 Spring Data 仓储接口）
        repository = new WatchlistRepository(jdbc);
    }

    @Test
    void watchlistGetOrCreateIsIdempotentPerUser() {
        long first = repository.watchlistId(42L);
        long second = repository.watchlistId(42L);
        assertThat(first).isPositive();
        assertThat(second).isEqualTo(first);
        assertThat(repository.watchlistId(43L)).isNotEqualTo(first);
    }

    @Test
    void roundTripsItemWithGroupIdsArrayProjection() {
        long wl = repository.watchlistId(42L);
        repository.insertItem(wl, 42L, "600001.SH", "核心票", 0, List.of(3L, 1L, 2L));

        WatchlistRepository.ItemRow loaded = repository.item(42L, "600001.SH").orElseThrow();
        assertThat(loaded.id()).isPositive();
        assertThat(loaded.symbol()).isEqualTo("600001.SH");
        assertThat(loaded.note()).isEqualTo("核心票");
        // group_ids 聚合投影：数组序 = 归入顺序（非 id 序）
        assertThat(loaded.groupIds()).containsExactly(3L, 1L, 2L);
        assertThat(loaded.addedAt()).isNotNull();

        // 摘标签保序：移除中间元素，其余相对顺序不变
        repository.updateItemGroupIds(loaded.id(), 42L, List.of(3L, 2L));
        assertThat(repository.item(42L, "600001.SH").orElseThrow().groupIds())
                .containsExactly(3L, 2L);

        // 空数组 = 未分组
        repository.updateItemGroupIds(loaded.id(), 42L, List.of());
        assertThat(repository.item(42L, "600001.SH").orElseThrow().groupIds()).isEmpty();
    }

    @Test
    void enforcesUniqueSymbolPerWatchlist() {
        long wl = repository.watchlistId(42L);
        // 同 symbol 不同用户互不干扰（watchlist_id 不同）
        long other = repository.watchlistId(43L);
        repository.insertItem(other, 43L, "600001.SH", "", 0, List.of());
        repository.insertItem(wl, 42L, "600001.SH", "", 0, List.of());
        assertThat(repository.items(43L)).hasSize(1);
        // UNIQUE(watchlist_id, symbol) 防重复加自选——放最后（@DataJdbcTest 事务内
        // 违反约束即中止事务，其后语句不再执行）
        assertThatThrownBy(() -> repository.insertItem(wl, 42L, "600001.SH", "", 1, List.of()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void itemOrderingIsSortAscThenIdAscStable() {
        long wl = repository.watchlistId(42L);
        // 乱序插入：sort 相同时 id 升序兜底（稳定性）；sort 小者在前
        repository.insertItem(wl, 42L, "000001.SZ", "", 5, List.of());
        repository.insertItem(wl, 42L, "600001.SH", "", 1, List.of());
        repository.insertItem(wl, 42L, "300001.SZ", "", 5, List.of());
        repository.insertItem(wl, 42L, "830001.BJ", "", 0, List.of());

        assertThat(repository.items(42L).stream().map(WatchlistRepository.ItemRow::symbol).toList())
                .containsExactly("830001.BJ", "600001.SH", "000001.SZ", "300001.SZ");

        // sort 全量重排（置顶/新加的写回路径）：改写后次序即时生效
        WatchlistRepository.ItemRow last = repository.items(42L).get(3);
        repository.updateItemSort(last.id(), 42L, -1);
        assertThat(repository.items(42L).get(0).symbol()).isEqualTo("300001.SZ");
    }

    @Test
    void deleteAndClearReturnAffectedCounts() {
        long wl = repository.watchlistId(42L);
        repository.insertItem(wl, 42L, "600001.SH", "", 0, List.of());
        repository.insertItem(wl, 42L, "000001.SZ", "", 1, List.of());
        repository.insertItem(wl, 42L, "300001.SZ", "", 2, List.of());

        assertThat(repository.deleteItem(42L, "000001.SZ")).isEqualTo(1);
        assertThat(repository.deleteItem(42L, "000001.SZ")).isZero();   // 幂等（TSP 静默）
        assertThat(repository.deleteAllItems(42L)).isEqualTo(2);
        assertThat(repository.items(42L)).isEmpty();
        assertThat(repository.deleteAllItems(42L)).isZero();
    }

    @Test
    void stripGroupRemovesTagFromAllMemberItemsKeepingOrder() {
        long wl = repository.watchlistId(42L);
        repository.insertItem(wl, 42L, "600001.SH", "", 0, List.of(7L, 9L));
        repository.insertItem(wl, 42L, "000001.SZ", "", 1, List.of(9L));
        repository.insertItem(wl, 42L, "300001.SZ", "", 2, List.of());

        int touched = repository.stripGroupFromItems(42L, 9L);
        assertThat(touched).isEqualTo(2);
        assertThat(repository.item(42L, "600001.SH").orElseThrow().groupIds())
                .containsExactly(7L);
        assertThat(repository.item(42L, "000001.SZ").orElseThrow().groupIds()).isEmpty();
        assertThat(repository.item(42L, "300001.SZ").orElseThrow().groupIds()).isEmpty();
    }

    @Test
    void groupsRoundTripWithAppendSortAndUniqueName() {
        long g1 = repository.insertGroup(42L, "科创板", "violet");
        long g2 = repository.insertGroup(42L, "情绪周期", "rose");

        List<WatchlistRepository.GroupRow> groups = repository.groups(42L);
        assertThat(groups).hasSize(2);
        assertThat(groups.get(0).id()).isEqualTo(g1);   // 追加序 = sort 升序
        assertThat(groups.get(1).id()).isEqualTo(g2);
        assertThat(groups.get(0).name()).isEqualTo("科创板");
        assertThat(groups.get(0).color()).isEqualTo("violet");

        // 同名不同用户互不干扰
        repository.insertGroup(43L, "科创板", "sky");
        assertThat(repository.groups(43L)).hasSize(1);

        // rename（color 保留语义在 SQL COALESCE）+ reorder 写回
        repository.updateGroup(42L, g1, "科创", null);
        assertThat(repository.group(42L, g1).orElseThrow().color()).isEqualTo("violet");
        assertThat(repository.group(42L, g1).orElseThrow().name()).isEqualTo("科创");

        repository.updateGroupSort(g2, 42L, -1);
        assertThat(repository.groups(42L).get(0).id()).isEqualTo(g2);

        // 用户隔离
        assertThat(repository.group(43L, g1)).isEmpty();
        assertThat(repository.deleteGroup(42L, g1)).isEqualTo(1);
        assertThat(repository.deleteGroup(43L, g1)).isZero();

        // 写路径 user_id 谓词：跨用户 id 写不生效（隔离纵深防御）
        long wl42 = repository.watchlistId(42L);
        repository.insertItem(wl42, 42L, "600001.SH", "", 0, List.of());
        long wl43 = repository.watchlistId(43L);
        repository.insertItem(wl43, 43L, "000002.SZ", "", 0, List.of());
        WatchlistRepository.ItemRow mine = repository.items(42L).get(0);
        repository.updateItemGroupIds(mine.id(), 43L, List.of(9L));   // 他人 userId 写我的行 → 0 行
        assertThat(repository.item(42L, mine.symbol()).orElseThrow().groupIds()).isEmpty();
        repository.touchItem(mine.id(), 43L, "劫持", 99);             // 同上不生效
        WatchlistRepository.ItemRow after = repository.item(42L, mine.symbol()).orElseThrow();
        assertThat(after.note()).isEmpty();
        assertThat(after.sort()).isZero();
    }

    @Test
    void enforcesUniqueGroupNamePerUser() {
        repository.insertGroup(42L, "科创板", "violet");
        repository.insertGroup(42L, "情绪周期", "rose");
        // 同名不同用户互不干扰
        repository.insertGroup(43L, "科创板", "sky");
        assertThat(repository.groups(43L)).hasSize(1);
        // 用户内唯一名兜底（应用层 casefold 校验的 DB 后盾）——放最后（@DataJdbcTest
        // 事务内违反约束即中止事务，其后语句不再执行）
        assertThatThrownBy(() -> repository.insertGroup(42L, "科创板", "sky"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
