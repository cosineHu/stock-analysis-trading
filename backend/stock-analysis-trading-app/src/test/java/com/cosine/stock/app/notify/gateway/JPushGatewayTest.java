package com.cosine.stock.app.notify.gateway;

import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.storage.notify.DeviceTokenEntity;
import com.cosine.stock.infrastructure.storage.notify.DeviceTokenStore;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JPushGateway 单测（M10b）：未配置静默/无设备/渠道缺失、扇出 body 形状
 * （platform/audience/notification + Basic auth）、1011 失效清理。极光 REST 以
 * 环回 HttpServer 捕获（无真实外呼）；device_tokens 走内存仓储。
 */
class JPushGatewayTest {

    // ─────────────────────────────────────────────── device_tokens 内存仓储

    static class DeviceTokens implements DeviceTokenStore {

        private static final AtomicLong SEQ = new AtomicLong(1);

        final Map<Long, DeviceTokenEntity> store = new HashMap<>();
        private final Function<DeviceTokenEntity, Long> idOf = entity -> {
            try {
                Field field = entity.getClass().getDeclaredField("id");
                field.setAccessible(true);
                return (Long) field.get(entity);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        };
        private final BiConsumer<DeviceTokenEntity, Long> idSetter = (entity, id) -> {
            try {
                Field field = entity.getClass().getDeclaredField("id");
                field.setAccessible(true);
                field.set(entity, id);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        };

        @Override
        @SuppressWarnings("unchecked")
        public <S extends DeviceTokenEntity> S save(S entity) {
            if (entity.getId() == null) {
                try {
                    Field field = entity.getClass().getDeclaredField("id");
                    field.setAccessible(true);
                    field.set(entity, SEQ.incrementAndGet());
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
            store.put(entity.getId(), entity);
            return entity;
        }

        @Override
        public Optional<DeviceTokenEntity> findById(Long id) {
            return Optional.ofNullable(store.get(id));
        }

        @Override
        public List<DeviceTokenEntity> findByUserId(Long userId) {
            return store.values().stream().filter(e -> e.getUserId().equals(userId)).toList();
        }

        @Override
        public Optional<DeviceTokenEntity> findByUserIdAndPlatformAndChannel(
                Long userId, String platform, String channel) {
            return findByUserId(userId).stream()
                    .filter(t -> t.getPlatform().equals(platform) && t.getChannel().equals(channel))
                    .findFirst();
        }

        @Override
        public void delete(DeviceTokenEntity entity) {
            store.remove(idOf.apply(entity));
        }

        @Override
        public void deleteById(Long id) {
            store.remove(id);
        }

        @Override
        public void deleteAllById(Iterable<? extends Long> ids) {
            for (Long id : ids) {
                store.remove(id);
            }
        }

        @Override
        public void deleteAll(Iterable<? extends DeviceTokenEntity> entities) {
            entities.forEach(this::delete);
        }

        @Override
        public void deleteAll() {
            store.clear();
        }

        @Override
        public <S extends DeviceTokenEntity> List<S> saveAll(Iterable<S> entities) {
            List<S> out = new ArrayList<>();
            entities.forEach(out::add);
            for (S entity : out) {
                save(entity);
            }
            return out;
        }

        @Override
        public List<DeviceTokenEntity> findAllById(Iterable<Long> ids) {
            List<DeviceTokenEntity> out = new ArrayList<>();
            for (Long id : ids) {
                Optional.ofNullable(store.get(id)).ifPresent(out::add);
            }
            return out;
        }

        @Override
        public Iterable<DeviceTokenEntity> findAll() {
            return List.copyOf(store.values());
        }

        @Override
        public long count() {
            return store.size();
        }

        @Override
        public boolean existsById(Long id) {
            return store.containsKey(id);
        }
    }

    // ─────────────────────────────────────────────── 环回极光 REST 捕获

    HttpServer server;
    final List<String> paths = new ArrayList<>();
    final List<String> authHeaders = new ArrayList<>();
    final List<String> bodies = new ArrayList<>();
    volatile int status = 200;
    volatile String responseBody = "{\"msg_id\":\"1828256768\"}";

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v3/push", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    // ─────────────────────────────────────────────── 构造与用例

    private NotificationChannelEntity channelOf(long userId, long id) {
        NotificationChannelEntity channel =
                new NotificationChannelEntity(userId, "android_vendor", "phone", "{}", true);
        try {
            Field field = channel.getClass().getDeclaredField("id");
            field.setAccessible(true);
            field.set(channel, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return channel;
    }

    private JPushGateway gateway(NotificationChannelRepository channels, DeviceTokenStore store) {
        return new JPushGateway(channels, store,
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "test-appkey", "test-secret",
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    private NotifyGateway.Delivery delivery(long channelId) {
        return new NotifyGateway.Delivery(channelId, ChannelType.ANDROID_VENDOR, Map.of(), null,
                EventType.SYSTEM, "数据质量告警", "复权因子缺失");
    }

    @Test
    void supportsOnlyAndroidVendor() {
        assertThat(new JPushGateway(new PushDispatchTest.Channels(), new DeviceTokens(),
                "http://x", "k", "s",
                HttpClient.newBuilder().build()).supports())
                .containsExactly(ChannelType.ANDROID_VENDOR);
    }

    @Test
    void unconfiguredSkipsSilently() {
        PushDispatchTest.Channels channels = new PushDispatchTest.Channels();
        channels.save(channelOf(7L, 1L));
        NotifyGateway.SendResult result = new JPushGateway(channels, new DeviceTokens(),
                "http://127.0.0.1:1", "", "",
                HttpClient.newBuilder().build()).send(delivery(1L));
        assertThat(result.ok()).isFalse();
        assertThat(result.error()).contains("未配置");
    }

    @Test
    void fanoutSendsRestPushShapeWithBasicAuth() {
        PushDispatchTest.Channels channels = new PushDispatchTest.Channels();
        channels.save(channelOf(7L, 1L));
        DeviceTokens store = new DeviceTokens();
        store.save(new DeviceTokenEntity(7L, "android", "jpush", "rid-1", "1.0.0", Instant.now()));
        store.save(new DeviceTokenEntity(7L, "android", "jpush", "rid-2", "1.0.0", Instant.now()));

        NotifyGateway.SendResult result = gateway(channels, store).send(delivery(1L));

        assertThat(result.ok()).isTrue();
        assertThat(paths).containsExactly("/v3/push", "/v3/push");
        String expectedAuth = "Basic " + Base64.getEncoder()
                .encodeToString("test-appkey:test-secret".getBytes(StandardCharsets.UTF_8));
        assertThat(authHeaders).containsOnly(expectedAuth);
        assertThat(bodies.get(0))
                .contains("\"platform\":[\"android\"]")
                .contains("\"registration_id\":[\"rid-1\"]")
                .contains("\"alert\":\"复权因子缺失\"")
                .contains("\"title\":\"数据质量告警\"");
        // 200 + msg_id = 受理，不触发行清理
        assertThat(store.findByUserId(7L)).hasSize(2);
    }

    @Test
    void invalidRegistration1011CleansUpDeviceRow() {
        PushDispatchTest.Channels channels = new PushDispatchTest.Channels();
        channels.save(channelOf(7L, 1L));
        DeviceTokens store = new DeviceTokens();
        store.save(new DeviceTokenEntity(7L, "android", "jpush", "rid-gone", "1.0.0", Instant.now()));
        status = 200;
        responseBody = "{\"error\":{\"code\":1011,\"message\":\"cannot find device by audience\"}}";

        NotifyGateway.SendResult result = gateway(channels, store).send(delivery(1L));

        assertThat(result.ok()).isFalse();
        assertThat(result.error()).contains("1011");
        assertThat(store.findByUserId(7L)).as("1011 失效行顺手清理").isEmpty();
    }

    @Test
    void noDevicesOrMissingChannelFailsGracefully() {
        PushDispatchTest.Channels channels = new PushDispatchTest.Channels();
        channels.save(channelOf(7L, 1L));

        assertThat(gateway(channels, new DeviceTokens()).send(delivery(1L)).error())
                .contains("无已注册设备");
        assertThat(gateway(channels, new DeviceTokens()).send(delivery(99L)).error())
                .contains("渠道不存在");
    }
}
