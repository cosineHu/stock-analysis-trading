package com.cosine.stock.app.notify.executor;

import com.cosine.stock.app.notify.gateway.NotifyGateway;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票17 AC4/AC5：分发语义 —— 单事件命中多渠道；throttle_sec 窗口内聚合（时钟注入）；
 * 免打扰时段内 deferred（时钟注入，含跨午夜窗口）；渠道隔离（单渠道失败不影响其他）。
 */
class NotifyDispatchExeTest {

    /** 可拨动的时钟（时钟注入测试用）。 */
    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-09-06T10:00:00Z");

        void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        void advanceTo(LocalTime utcTime) {
            ZonedDateTime zdt = now.atZone(ZoneId.of("UTC"))
                    .with(utcTime);
            now = zdt.toInstant();
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** 记录型假网关：可对指定渠道注入失败。 */
    static class RecordingGateway implements NotifyGateway {
        final List<Delivery> deliveries = new ArrayList<>();
        final Set<ChannelType> supportedTypes;
        final Set<Long> failingChannels = new HashSet<>();

        RecordingGateway(ChannelType... types) {
            this.supportedTypes = new LinkedHashSet<>(List.of(types));
        }

        @Override
        public Set<ChannelType> supports() {
            return supportedTypes;
        }

        @Override
        public SendResult send(Delivery delivery) {
            deliveries.add(delivery);
            if (failingChannels.contains(delivery.channelId())) {
                return new SendResult(false, "boom-" + delivery.channelId(), 5);
            }
            return new SendResult(true, null, 3);
        }
    }

    /** 内存路由存储（继承替换 JdbcTemplate 路径）。 */
    static class FakeRouteStore extends NotificationRouteStore {
        final Map<String, NotificationRouteStore.NotifyRoute> routes = new LinkedHashMap<>();

        FakeRouteStore() {
            super(null);
        }

        void put(NotificationRouteStore.NotifyRoute route) {
            routes.put(route.userId() + ":" + route.eventType(), route);
        }

        @Override
        public Optional<NotificationRouteStore.NotifyRoute> find(long userId, String eventType) {
            return Optional.ofNullable(routes.get(userId + ":" + eventType));
        }

        @Override
        public List<NotificationRouteStore.NotifyRoute> listByUser(long userId) {
            return routes.values().stream().filter(r -> r.userId() == userId).toList();
        }

        @Override
        public List<NotificationRouteStore.NotifyRoute> listEnabledByEventType(String eventType) {
            return routes.values().stream()
                    .filter(r -> r.eventType().equals(eventType) && r.enabled())
                    .toList();
        }
    }

    static final String SECRET_JSON = "{\"secret\":\"topsecret\"}";

    static UserSecretProvider secretsOf(long channelId, String json) {
        return (userId, providerKey) ->
                providerKey.equals("notify-channel:" + channelId) ? Optional.of(json) : Optional.empty();
    }

    @Test
    void noRouteMeansNoSend() {
        MutableClock clock = new MutableClock();
        RecordingGateway webhook = new RecordingGateway(ChannelType.WECOM_WEBHOOK);
        NotifyDispatchExe exe = new NotifyDispatchExe(new FakeRouteStore(),
                new NotifyTestStores.Channels(), secretsOf(1, SECRET_JSON), List.of(webhook), clock);

        NotifyDispatchExe.Outcome outcome = exe.dispatch(7L, EventType.REPORT_READY, "t", "m");
        assertThat(outcome.sent()).isFalse();
        assertThat(outcome.throttled()).isFalse();
        assertThat(outcome.deferred()).isFalse();
        assertThat(webhook.deliveries).isEmpty();
    }

    @Test
    void singleEventHitsMultipleChannelsWithResolvedSecret() {
        MutableClock clock = new MutableClock();
        RecordingGateway webhook = new RecordingGateway(
                ChannelType.FEISHU_WEBHOOK, ChannelType.GENERIC_WEBHOOK);
        RecordingGateway email = new RecordingGateway(ChannelType.EMAIL);
        FakeRouteStore routes = new FakeRouteStore();
        routes.put(new NotificationRouteStore.NotifyRoute(
                7L, "SYSTEM", new long[]{1L, 2L}, 0, null, null, true, null));
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        channels.put(1L, 7L, "feishu_webhook", "ch-1", "{\"url\":\"http://fake/1\",\"secret_ref\":\"notify-channel:1\"}", true);
        channels.put(2L, 7L, "email", "ch-2", "{\"url\":\"http://fake/2\",\"secret_ref\":\"notify-channel:2\"}", true);
        NotifyDispatchExe exe = new NotifyDispatchExe(routes, channels,
                (userId, key) -> Optional.of(SECRET_JSON), List.of(webhook, email), clock);

        NotifyDispatchExe.Outcome outcome = exe.dispatch(7L, EventType.SYSTEM, "标题", "正文");
        assertThat(outcome.sent()).isTrue();
        assertThat(outcome.channels()).hasSize(2);
        assertThat(outcome.channels()).allSatisfy(NotifyDispatchExe.ChannelResult::ok);
        assertThat(webhook.deliveries).hasSize(1);
        assertThat(email.deliveries).hasSize(1);
        // 敏感子集已解密合并进投递（网关拿到明文 secret；绝不回传）
        assertThat(webhook.deliveries.get(0).secret()).isEqualTo("topsecret");
        assertThat(webhook.deliveries.get(0).title()).isEqualTo("标题");
        assertThat(email.deliveries.get(0).eventType()).isEqualTo(EventType.SYSTEM);
    }

    @Test
    void oneFailingChannelDoesNotBlockOthers() {
        MutableClock clock = new MutableClock();
        RecordingGateway webhook = new RecordingGateway(ChannelType.FEISHU_WEBHOOK);
        webhook.failingChannels.add(2L);
        FakeRouteStore routes = new FakeRouteStore();
        routes.put(new NotificationRouteStore.NotifyRoute(
                7L, "ABNORMAL", new long[]{1L, 2L}, 0, null, null, true, null));
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        channels.put(1L, 7L, "feishu_webhook", "ch-1", "{\"url\":\"http://fake/1\",\"secret_ref\":\"notify-channel:1\"}", true);
        channels.put(2L, 7L, "feishu_webhook", "ch-2", "{\"url\":\"http://fake/2\",\"secret_ref\":\"notify-channel:2\"}", true);
        NotifyDispatchExe exe = new NotifyDispatchExe(routes, channels,
                (userId, key) -> Optional.empty(), List.of(webhook), clock);

        NotifyDispatchExe.Outcome outcome = exe.dispatch(7L, EventType.ABNORMAL, "t", "m");
        assertThat(outcome.sent()).isTrue();   // 至少一个渠道成功
        assertThat(outcome.channels()).hasSize(2);
        assertThat(outcome.channels().get(0).ok()).isTrue();
        assertThat(outcome.channels().get(1).ok()).isFalse();
        assertThat(outcome.channels().get(1).error()).contains("boom-2");
    }

    @Test
    void throttleWindowAggregatesRepeatsWithInjectedClock() {
        MutableClock clock = new MutableClock();
        RecordingGateway webhook = new RecordingGateway(ChannelType.WECOM_WEBHOOK);
        FakeRouteStore routes = new FakeRouteStore();
        routes.put(new NotificationRouteStore.NotifyRoute(
                7L, "MONITOR_HIT", new long[]{1L}, 60, null, null, true, null));
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        channels.put(1L, 7L, "wecom_webhook", "ch-1", "{\"url\":\"http://fake/1\",\"secret_ref\":\"notify-channel:1\"}", true);
        NotifyDispatchExe exe = new NotifyDispatchExe(routes, channels,
                (userId, key) -> Optional.empty(), List.of(webhook), clock);

        assertThat(exe.dispatch(7L, EventType.MONITOR_HIT, "t1", "m1").sent()).isTrue();
        assertThat(webhook.deliveries).hasSize(1);

        clock.advanceSeconds(30);   // 窗口内（60s）
        NotifyDispatchExe.Outcome aggregated = exe.dispatch(7L, EventType.MONITOR_HIT, "t2", "m2");
        assertThat(aggregated.sent()).isFalse();
        assertThat(aggregated.throttled()).isTrue();
        assertThat(webhook.deliveries).hasSize(1);                 // 未二次投递
        assertThat(exe.aggregatedCount(7L, EventType.MONITOR_HIT)).isEqualTo(1);

        clock.advanceSeconds(31);   // t0+61s：窗口已过
        assertThat(exe.dispatch(7L, EventType.MONITOR_HIT, "t3", "m3").sent()).isTrue();
        assertThat(webhook.deliveries).hasSize(2);
    }

    @Test
    void zeroThrottleNeverAggregates() {
        MutableClock clock = new MutableClock();
        RecordingGateway webhook = new RecordingGateway(ChannelType.WECOM_WEBHOOK);
        FakeRouteStore routes = new FakeRouteStore();
        routes.put(new NotificationRouteStore.NotifyRoute(
                7L, "REPORT_READY", new long[]{1L}, 0, null, null, true, null));
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        channels.put(1L, 7L, "wecom_webhook", "ch-1", "{\"url\":\"http://fake/1\",\"secret_ref\":\"notify-channel:1\"}", true);
        NotifyDispatchExe exe = new NotifyDispatchExe(routes, channels,
                (userId, key) -> Optional.empty(), List.of(webhook), clock);

        for (int i = 0; i < 3; i++) {
            assertThat(exe.dispatch(7L, EventType.REPORT_READY, "t", "m").sent()).isTrue();
            clock.advanceSeconds(1);
        }
        assertThat(webhook.deliveries).hasSize(3);
    }

    @Test
    void quietHoursDeferWithinWindowIncludingOvernight() {
        MutableClock clock = new MutableClock();
        clock.advanceTo(LocalTime.of(23, 0));   // 跨午夜窗口 22:00-07:00 内
        RecordingGateway webhook = new RecordingGateway(ChannelType.WECOM_WEBHOOK);
        FakeRouteStore routes = new FakeRouteStore();
        routes.put(new NotificationRouteStore.NotifyRoute(
                7L, "SYSTEM", new long[]{1L}, 0,
                LocalTime.of(22, 0), LocalTime.of(7, 0), true, null));
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        channels.put(1L, 7L, "wecom_webhook", "ch-1", "{\"url\":\"http://fake/1\",\"secret_ref\":\"notify-channel:1\"}", true);
        NotifyDispatchExe exe = new NotifyDispatchExe(routes, channels,
                (userId, key) -> Optional.empty(), List.of(webhook), clock);

        NotifyDispatchExe.Outcome deferred = exe.dispatch(7L, EventType.SYSTEM, "t", "m");
        assertThat(deferred.deferred()).isTrue();
        assertThat(deferred.sent()).isFalse();
        assertThat(webhook.deliveries).isEmpty();
        assertThat(exe.deferredCount(7L, EventType.SYSTEM)).isEqualTo(1);

        // 时钟拨到窗口外（白天 12:00）→ 正常发出
        clock.advanceTo(LocalTime.of(12, 0));
        assertThat(exe.dispatch(7L, EventType.SYSTEM, "t", "m").sent()).isTrue();
        assertThat(webhook.deliveries).hasSize(1);
    }

    @Test
    void quietHoursCheckedBeforeThrottle() {
        MutableClock clock = new MutableClock();
        clock.advanceTo(LocalTime.of(23, 0));
        RecordingGateway webhook = new RecordingGateway(ChannelType.WECOM_WEBHOOK);
        FakeRouteStore routes = new FakeRouteStore();
        routes.put(new NotificationRouteStore.NotifyRoute(
                7L, "SYSTEM", new long[]{1L}, 3600,
                LocalTime.of(22, 0), LocalTime.of(7, 0), true, null));
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        channels.put(1L, 7L, "wecom_webhook", "ch-1", "{\"url\":\"http://fake/1\",\"secret_ref\":\"notify-channel:1\"}", true);
        NotifyDispatchExe exe = new NotifyDispatchExe(routes, channels,
                (userId, key) -> Optional.empty(), List.of(webhook), clock);

        assertThat(exe.dispatch(7L, EventType.SYSTEM, "t", "m").deferred()).isTrue();
        clock.advanceTo(LocalTime.of(6, 0));   // 仍在窗口内：继续 deferred（不启动 throttle 窗口）
        assertThat(exe.dispatch(7L, EventType.SYSTEM, "t", "m").deferred()).isTrue();
        clock.advanceTo(LocalTime.of(8, 0));   // 出窗口 → 直接发出（throttle 从未启动）
        assertThat(exe.dispatch(7L, EventType.SYSTEM, "t", "m").sent()).isTrue();
        assertThat(webhook.deliveries).hasSize(1);
        assertThat(exe.aggregatedCount(7L, EventType.SYSTEM)).isZero();
    }

    @Test
    void foreignOrDisabledChannelsAreSkipped() {
        MutableClock clock = new MutableClock();
        RecordingGateway webhook = new RecordingGateway(ChannelType.WECOM_WEBHOOK);
        FakeRouteStore routes = new FakeRouteStore();
        routes.put(new NotificationRouteStore.NotifyRoute(
                7L, "SYSTEM", new long[]{1L, 2L, 3L}, 0, null, null, true, null));
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        channels.put(1L, 7L, "wecom_webhook", "ch-1", "{\"url\":\"http://fake/1\",\"secret_ref\":\"notify-channel:1\"}", true);
        channels.put(2L, 9L, "wecom_webhook", "ch-2", "{\"url\":\"http://fake/2\",\"secret_ref\":\"notify-channel:2\"}", true);   // 别人的渠道
        channels.put(3L, 7L, "wecom_webhook", "ch-3", "{\"url\":\"http://fake/3\",\"secret_ref\":\"notify-channel:3\"}", false);  // 停用
        NotifyDispatchExe exe = new NotifyDispatchExe(routes, channels,
                (userId, key) -> Optional.empty(), List.of(webhook), clock);

        NotifyDispatchExe.Outcome outcome = exe.dispatch(7L, EventType.SYSTEM, "t", "m");
        assertThat(outcome.sent()).isTrue();
        assertThat(webhook.deliveries).hasSize(1);   // 只有渠道 1 实际投递
        assertThat(outcome.channels().get(1).ok()).isFalse();
        assertThat(outcome.channels().get(2).ok()).isFalse();
    }

    @Test
    void disabledRouteIsIgnored() {
        MutableClock clock = new MutableClock();
        RecordingGateway webhook = new RecordingGateway(ChannelType.WECOM_WEBHOOK);
        FakeRouteStore routes = new FakeRouteStore();
        routes.put(new NotificationRouteStore.NotifyRoute(
                7L, "SYSTEM", new long[]{1L}, 0, null, null, false, null));
        NotifyDispatchExe exe = new NotifyDispatchExe(routes, new NotifyTestStores.Channels(),
                (userId, key) -> Optional.empty(), List.of(webhook), clock);

        NotifyDispatchExe.Outcome outcome = exe.dispatch(7L, EventType.SYSTEM, "t", "m");
        assertThat(outcome.sent()).isFalse();
        assertThat(webhook.deliveries).isEmpty();
    }
}
