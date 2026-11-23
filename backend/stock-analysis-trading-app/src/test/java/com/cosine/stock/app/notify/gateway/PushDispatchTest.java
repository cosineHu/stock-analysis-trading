package com.cosine.stock.app.notify.gateway;

import com.cosine.stock.app.notify.WebPushFanout;
import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.notify.webpush.WebPushSender;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionEntity;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.springframework.data.repository.CrudRepository;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M9-06：web_push 渠道网关分发面单测——未配置静默跳过、无订阅设备不投递、
 * 多设备扇出任一成功即 ok、payload 形状（{title,message,eventType}）、410 失效
 * 订阅顺手清理。
 */
class PushDispatchTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 内存仓储基座（CrudRepository 全抽象面；app.notify.executor 测试同款思路）。 */
    abstract static class MapRepo<T, ID> implements CrudRepository<T, ID> {

        final LinkedHashMap<ID, T> store = new LinkedHashMap<>();
        final Function<T, ID> idOf;
        final BiConsumer<T, ID> idSetter;
        final Supplier<ID> idGen;

        MapRepo(Function<T, ID> idOf, BiConsumer<T, ID> idSetter, Supplier<ID> idGen) {
            this.idOf = idOf;
            this.idSetter = idSetter;
            this.idGen = idGen;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <S extends T> S save(S entity) {
            ID id = idOf.apply(entity);
            if (id == null) {
                id = idGen.get();
                idSetter.accept(entity, id);
            }
            store.put(id, entity);
            return entity;
        }

        @Override
        public <S extends T> List<S> saveAll(Iterable<S> entities) {
            List<S> out = new ArrayList<>();
            entities.forEach(out::add);
            return out;
        }

        @Override
        public Optional<T> findById(ID id) {
            return Optional.ofNullable(store.get(id));
        }

        @Override
        public boolean existsById(ID id) {
            return store.containsKey(id);
        }

        @Override
        public List<T> findAll() {
            return List.copyOf(store.values());
        }

        @Override
        public List<T> findAllById(Iterable<ID> ids) {
            List<T> out = new ArrayList<>();
            for (ID id : ids) {
                Optional.ofNullable(store.get(id)).ifPresent(out::add);
            }
            return out;
        }

        @Override
        public long count() {
            return store.size();
        }

        @Override
        public void deleteById(ID id) {
            store.remove(id);
        }

        @Override
        public void delete(T entity) {
            store.remove(idOf.apply(entity));
        }

        @Override
        public void deleteAllById(Iterable<? extends ID> ids) {
            for (ID id : ids) {
                store.remove(id);
            }
        }

        @Override
        public void deleteAll(Iterable<? extends T> entities) {
            entities.forEach(this::delete);
        }

        @Override
        public void deleteAll() {
            store.clear();
        }
    }

    static class Channels extends MapRepo<NotificationChannelEntity, Long>
            implements NotificationChannelRepository {

        Channels() {
            super(NotificationChannelEntity::getId, setField("id"), COUNTER::incrementAndGet);
        }

        private static final AtomicLong COUNTER = new AtomicLong(0);

        @Override
        public List<NotificationChannelEntity> findByUserIdOrderByIdAsc(Long userId) {
            throw new UnsupportedOperationException("分发面单测不需要");
        }

        @Override
        public Optional<NotificationChannelEntity> findByUserIdAndId(Long userId, Long id) {
            return Optional.ofNullable(store.get(id)).filter(e -> e.getUserId().equals(userId));
        }

        @Override
        public Optional<NotificationChannelEntity> findByUserIdAndName(Long userId, String name) {
            throw new UnsupportedOperationException("分发面单测不需要");
        }
    }

    static class Subs extends MapRepo<PushSubscriptionEntity, Long>
            implements PushSubscriptionRepository {

        Subs() {
            super(PushSubscriptionEntity::getId, setField("id"), S_COUNTER::incrementAndGet);
        }

        private static final AtomicLong S_COUNTER = new AtomicLong(0);

        @Override
        public List<PushSubscriptionEntity> findByUserId(Long userId) {
            return store.values().stream().filter(e -> e.getUserId().equals(userId)).toList();
        }

        @Override
        public Optional<PushSubscriptionEntity> findByEndpoint(String endpoint) {
            return store.values().stream().filter(e -> e.getEndpoint().equals(endpoint)).findFirst();
        }
    }

    static <T, V> BiConsumer<T, V> setField(String name) {
        return (entity, value) -> {
            try {
                Field field = entity.getClass().getDeclaredField(name);
                field.setAccessible(true);
                field.set(entity, value);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    /** 可编程假投递器：覆写公有投递缝（不触真实 VAPID 服务）；记录投递并返回预置结果。 */
    static class FakeSender extends WebPushSender {
        final List<String> sentEndpoints = new ArrayList<>();
        final List<String> payloads = new ArrayList<>();
        PushResult next = new PushResult(true, 201, null, 1);

        FakeSender() {
            super("pub", "priv", "mailto:test@example.com", 3600);
        }

        @Override
        public PushResult send(String endpoint, String p256dh, String auth, String payload) {
            sentEndpoints.add(endpoint);
            payloads.add(payload);
            return next;
        }
    }

    static NotifyGateway.Delivery delivery(long channelId) {
        return new NotifyGateway.Delivery(channelId, ChannelType.WEB_PUSH, Map.of(), null,
                EventType.SYSTEM, "数据质量告警", "复权因子缺失");
    }

    static NotificationChannelEntity channelOf(long userId) {
        NotificationChannelEntity channel =
                new NotificationChannelEntity(userId, "web_push", "phone", "{}", true);
        setField("id").accept(channel, 1L);
        return channel;
    }

    @Test
    void supportsOnlyWebPush() {
        assertThat(new PushDispatch(new Channels(), new WebPushFanout(new Subs(), new FakeSender())).supports())
                .containsExactly(ChannelType.WEB_PUSH);
    }

    @Test
    void unconfiguredSenderSkipsSilently() {
        WebPushSender unconfigured = new WebPushSender("", "", "mailto:x@example.com", 60);
        assertThat(unconfigured.configured()).isFalse();

        Channels channels = new Channels();
        channels.save(channelOf(7L));
        NotifyGateway.SendResult sent =
                new PushDispatch(channels, new WebPushFanout(new Subs(), unconfigured)).send(delivery(1L));
        assertThat(sent.ok()).isFalse();
        assertThat(sent.error()).contains("未配置");
    }

    @Test
    void missingChannelOrNoSubscriptionsFailsGracefully() {
        Channels channels = new Channels();
        channels.save(channelOf(7L));

        // 渠道不存在
        NotifyGateway.SendResult ghost =
                new PushDispatch(channels, new WebPushFanout(new Subs(), new FakeSender())).send(delivery(99L));
        assertThat(ghost.ok()).isFalse();

        // 无订阅设备
        NotifyGateway.SendResult result =
                new PushDispatch(channels, new WebPushFanout(new Subs(), new FakeSender())).send(delivery(1L));
        assertThat(result.ok()).isFalse();
        assertThat(result.error()).contains("无已订阅设备");
    }

    @Test
    void fansOutToAllDevicesAndAnySuccessMeansOk() throws Exception {
        Channels channels = new Channels();
        channels.save(channelOf(7L));
        Subs subs = new Subs();
        subs.save(new PushSubscriptionEntity(7L, "https://push.example.com/dev-1", "k1", "a1"));
        subs.save(new PushSubscriptionEntity(7L, "https://push.example.com/dev-2", "k2", "a2"));

        FakeSender sender = new FakeSender();
        NotifyGateway.SendResult result = new PushDispatch(channels, new WebPushFanout(subs, sender)).send(delivery(1L));

        assertThat(result.ok()).isTrue();
        assertThat(sender.sentEndpoints).containsExactlyInAnyOrder(
                "https://push.example.com/dev-1", "https://push.example.com/dev-2");

        // payload 形状：{title, message, eventType, path}
        JsonNode payload = JSON.readTree(sender.payloads.get(0));
        assertThat(payload.get("title").asText()).isEqualTo("数据质量告警");
        assertThat(payload.get("message").asText()).isEqualTo("复权因子缺失");
        assertThat(payload.get("eventType").asText()).isEqualTo("SYSTEM");
        // M97：SYSTEM 类落首页（全映射见 mobilePathMappingCoversAllEventTypes）
        assertThat(payload.get("path").asText()).isEqualTo("/m/");
    }

    /**
     * M97：事件类型 → 移动端深链。移动端 SW（push-sw.js 的 notificationclick）
     * 消费 {@code data.path} 做「点通知跳对应页」——后端此前从不产出该字段，
     * 所有推送点开都落首页（半截实现：消费端就绪、生产端缺位）。本测试锁全枚举。
     */
    @Test
    void mobilePathMappingCoversAllEventTypes() {
        assertThat(PushDispatch.mobilePathFor(EventType.MONITOR_HIT)).isEqualTo("/m/alerts");
        assertThat(PushDispatch.mobilePathFor(EventType.ABNORMAL)).isEqualTo("/m/abnormal");
        assertThat(PushDispatch.mobilePathFor(EventType.REPORT_READY)).isEqualTo("/m/daily");
        assertThat(PushDispatch.mobilePathFor(EventType.BACKTEST_DONE)).isEqualTo("/m/lab");
        assertThat(PushDispatch.mobilePathFor(EventType.SYSTEM)).isEqualTo("/m/");
        assertThat(PushDispatch.mobilePathFor(EventType.TEST)).isEqualTo("/m/");
        // null 不抛（推送体构造不该因缺类型失败）
        assertThat(PushDispatch.mobilePathFor(null)).isEqualTo("/m/");
        // 全枚举都被覆盖（将来加新事件类型时这条会红，提醒补映射）
        for (EventType t : EventType.values()) {
            assertThat(PushDispatch.mobilePathFor(t)).as("事件类型 %s 须有映射", t)
                    .startsWith("/m/");
        }
    }

    @Test
    void goneSubscriptionIsCleanedUpOn410() {
        Channels channels = new Channels();
        channels.save(channelOf(7L));
        Subs subs = new Subs();
        subs.save(new PushSubscriptionEntity(7L, "https://push.example.com/gone", "k", "a"));

        FakeSender sender = new FakeSender();
        sender.next = new WebPushSender.PushResult(false, 410, "HTTP 410", 1);
        NotifyGateway.SendResult result = new PushDispatch(channels, new WebPushFanout(subs, sender)).send(delivery(1L));

        assertThat(result.ok()).isFalse();
        assertThat(subs.findByEndpoint("https://push.example.com/gone")).isEmpty();   // 失效清理
        assertThat(sender.sentEndpoints).hasSize(1);
    }

    @Test
    void allDevicesFailedReportsFailureWithReason() {
        Channels channels = new Channels();
        channels.save(channelOf(7L));
        Subs subs = new Subs();
        subs.save(new PushSubscriptionEntity(7L, "https://push.example.com/dev-1", "k1", "a1"));

        FakeSender sender = new FakeSender();
        sender.next = new WebPushSender.PushResult(false, 500, "HTTP 500", 2);
        NotifyGateway.SendResult result = new PushDispatch(channels, new WebPushFanout(subs, sender)).send(delivery(1L));

        assertThat(result.ok()).isFalse();
        assertThat(result.error()).contains("全部设备投递失败");
    }
}
