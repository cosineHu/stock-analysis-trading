package com.cosine.stock.infrastructure.storage.notify;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票17 S3：notification_channels 往返（jsonb config / UNIQUE(user_id, name)）+
 * notification_routes 往返（BIGINT[] channel_ids 往返、TIME 免打扰可空、upsert 覆盖）。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class NotificationPersistenceTest extends AbstractPersistenceTest {

    @Autowired
    NotificationChannelRepository repository;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void roundTripsChannelWithJsonbConfigAndFlags() {
        NotificationChannelEntity saved = repository.save(new NotificationChannelEntity(
                42L, "feishu_webhook", "feishu-main",
                "{\"url\":\"https://open.feishu.cn/hook/abc\",\"secret_ref\":\"notify-channel:1\"}",
                true));
        assertThat(saved.getId()).isNotNull();

        NotificationChannelEntity loaded = repository.findById(saved.getId()).orElseThrow();
        assertThat(loaded.getUserId()).isEqualTo(42L);
        assertThat(loaded.getChannelType()).isEqualTo("feishu_webhook");
        assertThat(loaded.getName()).isEqualTo("feishu-main");
        assertThat(loaded.getConfig()).contains("secret_ref").doesNotContain("s3cret");
        assertThat(loaded.isEnabled()).isTrue();
        assertThat(loaded.getCreatedAt()).isNotNull();
        assertThat(loaded.getUpdatedAt()).isNotNull();

        loaded.applyUpdate("email", "mail-main",
                "{\"smtp_host\":\"smtp.example.com\",\"secret_ref\":\"notify-channel:1\"}", false);
        repository.save(loaded);
        assertThat(repository.count()).isEqualTo(1);
        NotificationChannelEntity updated = repository.findById(saved.getId()).orElseThrow();
        assertThat(updated.getChannelType()).isEqualTo("email");
        assertThat(updated.getName()).isEqualTo("mail-main");
        assertThat(updated.isEnabled()).isFalse();
    }

    @Test
    void enforcesUniqueUserName() {
        repository.save(new NotificationChannelEntity(7L, "email", "dup", "{}", true));
        assertThatThrownBy(() -> repository.save(new NotificationChannelEntity(
                7L, "email", "dup", "{}", true)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void derivedQueriesFilterByUser() {
        repository.save(new NotificationChannelEntity(9L, "email", "a", "{}", true));
        repository.save(new NotificationChannelEntity(9L, "email", "b", "{}", false));
        repository.save(new NotificationChannelEntity(8L, "email", "a", "{}", true));

        assertThat(repository.findByUserIdOrderByIdAsc(9L)).hasSize(2);
        assertThat(repository.findByUserIdAndId(9L,
                repository.findByUserIdOrderByIdAsc(9L).get(0).getId())).isPresent();
        assertThat(repository.findByUserIdAndId(9L, 999L)).isEmpty();
        assertThat(repository.findByUserIdAndName(9L, "b").orElseThrow().isEnabled()).isFalse();
    }

    @Test
    void routeStoreRoundTripsBigintArrayAndQuietHours() {
        NotificationRouteStore store = new NotificationRouteStore(jdbc);
        NotificationRouteStore.NotifyRoute route = new NotificationRouteStore.NotifyRoute(
                11L, "SYSTEM", new long[]{101L, 202L, 303L}, 60,
                LocalTime.of(22, 0), LocalTime.of(7, 0), true, null);
        store.upsert(route);

        Optional<NotificationRouteStore.NotifyRoute> loaded = store.find(11L, "SYSTEM");
        assertThat(loaded).isPresent();
        assertThat(loaded.orElseThrow().channelIds()).isEqualTo(new long[]{101L, 202L, 303L});
        assertThat(loaded.orElseThrow().throttleSec()).isEqualTo(60);
        assertThat(loaded.orElseThrow().quietStart()).isEqualTo(LocalTime.of(22, 0));
        assertThat(loaded.orElseThrow().quietEnd()).isEqualTo(LocalTime.of(7, 0));
        assertThat(loaded.orElseThrow().enabled()).isTrue();
        assertThat(loaded.orElseThrow().updatedAt()).isNotNull();

        store.upsert(new NotificationRouteStore.NotifyRoute(
                11L, "MONITOR_HIT", new long[]{}, 0, null, null, false, null));
        NotificationRouteStore.NotifyRoute noQuiet = store.find(11L, "MONITOR_HIT").orElseThrow();
        assertThat(noQuiet.channelIds()).isEmpty();
        assertThat(noQuiet.quietStart()).isNull();
        assertThat(noQuiet.quietEnd()).isNull();
        assertThat(noQuiet.enabled()).isFalse();
    }

    @Test
    void routeUpsertOverwritesSameUserEventType() {
        NotificationRouteStore store = new NotificationRouteStore(jdbc);
        store.upsert(new NotificationRouteStore.NotifyRoute(
                12L, "SYSTEM", new long[]{1L}, 0, null, null, true, null));
        store.upsert(new NotificationRouteStore.NotifyRoute(
                12L, "SYSTEM", new long[]{1L, 2L}, 300, null, null, true, null));

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM notification_routes WHERE user_id = 12", Integer.class)).isEqualTo(1);
        NotificationRouteStore.NotifyRoute overwritten = store.find(12L, "SYSTEM").orElseThrow();
        assertThat(Arrays.stream(overwritten.channelIds()).boxed().toList())
                .containsExactly(1L, 2L);
        assertThat(overwritten.throttleSec()).isEqualTo(300);

        assertThat(store.listByUser(12L)).hasSize(1);
        assertThat(store.listEnabledByEventType("SYSTEM").stream()
                .map(NotificationRouteStore.NotifyRoute::userId))
                .contains(12L);
    }
}
