package com.cosine.stock.infrastructure.storage.datasource;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票18 S3：user_data_sources 往返（jsonb capabilities / UNIQUE(user_id, name)）+
 * user_dataset_routing upsert 覆盖 + sys_data_source_pool 捐赠写入 / 最新条目 / 管理员元数据列表
 * （密文列与 user_secrets 同构，元数据列表无密文）。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class DataSourcePersistenceTest extends AbstractPersistenceTest {

    @Autowired
    UserDataSourceRepository repository;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void roundTripsDataSourceWithJsonbCapabilitiesAndFlags() {
        UserDataSourceEntity saved = repository.save(new UserDataSourceEntity(
                42L, "tickflow", "tf-main", "starter", true));
        assertThat(saved.getId()).isNotNull();

        assertThat(repository.findById(saved.getId())).hasValueSatisfying(loaded -> {
            assertThat(loaded.getUserId()).isEqualTo(42L);
            assertThat(loaded.getProvider()).isEqualTo("tickflow");
            assertThat(loaded.getName()).isEqualTo("tf-main");
            assertThat(loaded.getTier()).isEqualTo("starter");
            assertThat(loaded.getCapabilities()).isNull();
            assertThat(loaded.isEnabled()).isTrue();
            assertThat(loaded.isDonated()).isFalse();
            assertThat(loaded.getCreatedAt()).isNotNull();
            assertThat(loaded.getUpdatedAt()).isNotNull();
        });

        // probe 回写 capabilities（唯一合法写入口）+ 捐赠标记
        saved.applyCapabilities("{\"valid\":true,\"tier\":\"starter\",\"capabilities\":[\"quote.batch\"]}");
        saved.markDonated();
        repository.save(saved);
        UserDataSourceEntity updated = repository.findById(saved.getId()).orElseThrow();
        assertThat(updated.getCapabilities()).contains("quote.batch").doesNotContain("sk-");
        assertThat(updated.isDonated()).isTrue();

        // 业务字段更新不动 capabilities
        updated.applyUpdate("tickflow", "tf-main", "pro", false);
        repository.save(updated);
        assertThat(repository.findById(saved.getId()).orElseThrow().getCapabilities())
                .contains("quote.batch");
    }

    @Test
    void enforcesUniqueUserAndName() {
        repository.save(new UserDataSourceEntity(7L, "fuyao", "dup", "standard", true));
        assertThatThrownBy(() -> repository.save(new UserDataSourceEntity(
                7L, "fuyao", "dup", "standard", true)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    /** 同名允许跨用户（UNIQUE(user_id, name) 只在用户内冲突）——独立事务防 aborted 连锁。 */
    @Test
    void sameNameAllowedAcrossUsers() {
        repository.save(new UserDataSourceEntity(7L, "fuyao", "dup", "standard", true));
        repository.save(new UserDataSourceEntity(8L, "fuyao", "dup", "standard", true));
        assertThat(repository.count()).isEqualTo(2);
    }

    @Test
    void derivedQueriesFilterByUser() {
        repository.save(new UserDataSourceEntity(9L, "tickflow", "a", "none", true));
        repository.save(new UserDataSourceEntity(9L, "fuyao", "b", "standard", false));
        repository.save(new UserDataSourceEntity(10L, "tickflow", "a", "starter", true));

        List<UserDataSourceEntity> mine = repository.findByUserIdOrderByIdAsc(9L);
        assertThat(mine).hasSize(2);
        assertThat(repository.findByUserIdAndId(9L, mine.get(0).getId())).isPresent();
        assertThat(repository.findByUserIdAndId(9L, 99999L)).isEmpty();
        assertThat(repository.findByUserIdAndName(9L, "b").orElseThrow().isEnabled()).isFalse();
    }

    @Test
    void routingStoreUpsertsAndDeletesPerUserDataset() {
        UserDatasetRoutingStore store = new UserDatasetRoutingStore(jdbc);

        store.upsert(new UserDatasetRoutingStore.UserRoute(
                11L, "DAILY_KLINE", "FUYAO", 5, null));
        store.upsert(new UserDatasetRoutingStore.UserRoute(
                11L, "SNAPSHOT", "TICKFLOW", 0, null));

        assertThat(store.find(11L, "DAILY_KLINE")).hasValueSatisfying(route -> {
            assertThat(route.provider()).isEqualTo("FUYAO");
            assertThat(route.priority()).isEqualTo(5);
            assertThat(route.updatedAt()).isNotNull();
        });
        assertThat(store.listByUser(11L)).hasSize(2);

        // UNIQUE(user_id, dataset) → 覆盖而非新增
        store.upsert(new UserDatasetRoutingStore.UserRoute(
                11L, "DAILY_KLINE", "TICKFLOW", 9, null));
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM user_dataset_routing WHERE user_id = 11", Integer.class))
                .isEqualTo(2);
        assertThat(store.find(11L, "DAILY_KLINE").orElseThrow().provider()).isEqualTo("TICKFLOW");
        assertThat(store.find(11L, "DAILY_KLINE").orElseThrow().priority()).isEqualTo(9);

        // 用户隔离 + 删除回落全局
        assertThat(store.listByUser(12L)).isEmpty();
        store.delete(11L, "DAILY_KLINE");
        assertThat(store.find(11L, "DAILY_KLINE")).isEmpty();
    }

    @Test
    void poolStoreRoundTripsCiphertextAndMetadataOnlyList() {
        SysDataSourcePoolStore store = new SysDataSourcePoolStore(jdbc);

        byte[] cipher = new byte[]{1, 2, 3, 4, 5};
        byte[] iv = new byte[]{9, 9, 9};
        byte[] tag = new byte[]{7, 7};
        long first = store.insertDonated("tickflow", "tf-donated",
                cipher, iv, tag, 1, 42L);
        long second = store.insertDonated("tickflow", "tf-newest",
                new byte[]{6, 7}, new byte[]{8}, new byte[]{9}, 1, 43L);
        assertThat(first).isPositive();
        assertThat(second).isGreaterThan(first);

        // 最新 enabled 条目（id 降序）：密文字节原样往返（解密瞬间的输入）
        Optional<SysDataSourcePoolStore.PoolEntry> latest = store.latestEnabled("tickflow");
        assertThat(latest).hasValueSatisfying(entry -> {
            assertThat(entry.id()).isEqualTo(second);
            assertThat(entry.ciphertext()).containsExactly(6, 7);
            assertThat(entry.iv()).containsExactly(8);
            assertThat(entry.authTag()).containsExactly(9);
            assertThat(entry.keyVersion()).isEqualTo(1);
            assertThat(entry.donatedBy()).isEqualTo(43L);
            assertThat(entry.enabled()).isTrue();
        });
        assertThat(store.latestEnabled("fuyao")).isEmpty();

        // 管理员列表 = 仅元数据（无密文列）
        List<SysDataSourcePoolStore.PoolEntryMeta> meta = store.listMeta();
        assertThat(meta).hasSize(2);
        assertThat(meta.get(0)).satisfies(m -> {
            assertThat(m.provider()).isEqualTo("tickflow");
            assertThat(m.label()).isEqualTo("tf-donated");
            assertThat(m.donatedBy()).isEqualTo(42L);
            assertThat(m.hasKey()).isTrue();
            assertThat(m.enabled()).isTrue();
        });
    }
}
