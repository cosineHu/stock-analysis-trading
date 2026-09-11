package com.cosine.stock.app.notify.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.notify.WebPushFanout;
import com.cosine.stock.client.dto.PushSubscribeCmd;
import com.cosine.stock.client.dto.PushSubscriptionVO;
import com.cosine.stock.client.exception.NotifyErrors;
import com.cosine.stock.infrastructure.notify.webpush.WebPushSender;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionEntity;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionRepository;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票 M9-06：订阅 CRUD 单元面——fail-closed 校验（endpoint http(s)/https 环回例外、
 * p256dh 65B 未压缩点、auth 16B）、UNIQUE(endpoint) 幂等 upsert（同设备换账号归属
 * 转移）、公钥下发透传。
 */
class PushSubscribeCmdExeTest {

    // ---- 内存仓储（CrudRepository 全抽象面 + 派生查询覆盖） ----

    static class Subscriptions extends InMemoryRepo<PushSubscriptionEntity, Long>
            implements PushSubscriptionRepository {

        Subscriptions() {
            super(PushSubscriptionEntity::getId, PushSubscribeCmdExeTest::setId,
                    () -> SEQ.incrementAndGet());
        }

        private static final AtomicLong SEQ = new AtomicLong(0);

        @Override
        public List<PushSubscriptionEntity> findByUserId(Long userId) {
            return store.values().stream().filter(e -> e.getUserId().equals(userId)).toList();
        }

        @Override
        public Optional<PushSubscriptionEntity> findByEndpoint(String endpoint) {
            return store.values().stream()
                    .filter(e -> e.getEndpoint().equals(endpoint)).findFirst();
        }
    }

    private static void setId(Object entity, Object id) {
        try {
            Field field = entity.getClass().getDeclaredField("id");
            field.setAccessible(true);
            field.set(entity, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static final String PUBLIC_KEY = "Bpk4 TEST-public-key _-marker";

    static PushSubscribeCmdExe exe(Subscriptions store) {
        WebPushSender sender = new WebPushSender(PUBLIC_KEY, "aa", "mailto:x@example.com", 60);
        return new PushSubscribeCmdExe(store, sender, new WebPushFanout(store, sender));
    }

    static final String P256DH = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(p256dhBytes());
    static final String AUTH = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(new byte[16]);

    /** 真实 P-256 公钥点（65B 未压缩）——sendTest 走真实 ECDH 加密链，假点会被 BC 拒。 */
    static byte[] p256dhBytes() {
        try {
            java.security.KeyPairGenerator gen = java.security.KeyPairGenerator.getInstance("EC", "SunEC");
            gen.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            byte[] spki = gen.generateKeyPair().getPublic().getEncoded();
            return java.util.Arrays.copyOfRange(spki, spki.length - 65, spki.length);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static PushSubscribeCmd cmd(String endpoint) {
        return new PushSubscribeCmd(endpoint, new PushSubscribeCmd.Keys(P256DH, AUTH));
    }

    static PushSubscribeCmd cmd(String endpoint, PushSubscribeCmd.Keys keys) {
        return new PushSubscribeCmd(endpoint, keys);
    }

    // ---- happy path：订阅 + 幂等 upsert ----

    @Test
    void subscribeStoresPerUserSubscription() {
        Subscriptions store = new Subscriptions();
        PushSubscriptionVO vo = exe(store).subscribe(7, cmd("https://fcm.googleapis.com/fcm/send/abc"));

        assertThat(vo.id()).isPositive();
        assertThat(vo.endpoint()).isEqualTo("https://fcm.googleapis.com/fcm/send/abc");
        assertThat(vo.createdAt()).isNotNull();
        assertThat(store.findByUserId(7L)).hasSize(1);
        // 密钥材料落库（投递要用），但 VO 绝不回显
        assertThat(store.findByUserId(7L).get(0).getP256dh()).isEqualTo(P256DH);
    }

    @Test
    void sameEndpointReSubscribesIdempotentlyAndReassignsOwner() {
        Subscriptions store = new Subscriptions();
        PushSubscribeCmdExe executor = exe(store);
        PushSubscriptionVO first = executor.subscribe(7, cmd("https://push.example.com/device-1"));
        PushSubscriptionVO second = executor.subscribe(9, cmd("https://push.example.com/device-1"));

        assertThat(second.id()).isEqualTo(first.id());     // UNIQUE(endpoint)：同设备一行
        assertThat(store.count()).isEqualTo(1);
        assertThat(store.findByEndpoint("https://push.example.com/device-1")
                .orElseThrow().getUserId()).isEqualTo(9L);  // 归属随最后一次订阅转移
    }

    @Test
    void listReturnsOnlyOwnedSubscriptions() {
        Subscriptions store = new Subscriptions();
        PushSubscribeCmdExe executor = exe(store);
        executor.subscribe(7, cmd("https://push.example.com/a"));
        executor.subscribe(7, cmd("https://push.example.com/b"));
        executor.subscribe(8, cmd("https://push.example.com/c"));

        List<PushSubscriptionVO> mine = executor.list(7);
        assertThat(mine).extracting(PushSubscriptionVO::endpoint)
                .containsExactlyInAnyOrder("https://push.example.com/a", "https://push.example.com/b");
    }

    // ---- fail-closed 校验 ----

    @Test
    void subscribeRejectsInvalidPayloads() {
        PushSubscribeCmdExe executor = exe(new Subscriptions());

        assertThatThrownBy(() -> executor.subscribe(7, null))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.SCHEMA_INVALID));

        // endpoint 缺失
        assertThatThrownBy(() -> executor.subscribe(7,
                new PushSubscribeCmd(" ", new PushSubscribeCmd.Keys(P256DH, AUTH))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("endpoint");

        // endpoint 非 http(s)
        assertThatThrownBy(() -> executor.subscribe(7,
                cmd("ftp://push.example.com/dev")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("http(s)");

        // 非 https 且非环回
        assertThatThrownBy(() -> executor.subscribe(7,
                cmd("http://push.example.com/dev")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("https");

        // 环回 http 放行（测试窄缝）
        assertThat(executor.subscribe(7, cmd("http://127.0.0.1:9999/push/loopback"))
                .endpoint()).isEqualTo("http://127.0.0.1:9999/push/loopback");

        // p256dh 非 base64url
        assertThatThrownBy(() -> executor.subscribe(7,
                cmd("https://push.example.com/dev", new PushSubscribeCmd.Keys("not-base64!!", AUTH))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("keys.p256dh");

        // p256dh 长度错（65B 之外的合法 base64url）
        assertThatThrownBy(() -> executor.subscribe(7,
                cmd("https://push.example.com/dev",
                        new PushSubscribeCmd.Keys(Base64.getUrlEncoder().withoutPadding()
                                .encodeToString(new byte[64]), AUTH))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("keys.p256dh");

        // auth 长度错（非 16B）
        assertThatThrownBy(() -> executor.subscribe(7,
                cmd("https://push.example.com/dev",
                        new PushSubscribeCmd.Keys(P256DH, Base64.getUrlEncoder().withoutPadding()
                                .encodeToString(new byte[12])))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("keys.auth");

        // keys 缺失
        assertThatThrownBy(() -> executor.subscribe(7,
                new PushSubscribeCmd("https://push.example.com/dev", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("keys");
    }

    // ---- VAPID 公钥下发面 ----

    @Test
    void vapidPublicKeyPassesThroughUnconfiguredAsEmpty() {
        WebPushSender sender = new WebPushSender("", "priv", "mailto:x@example.com", 60);
        assertThat(new PushSubscribeCmdExe(new Subscriptions(), sender,
                new WebPushFanout(new Subscriptions(), sender)).vapidPublicKey())
                .isEmpty();
    }

    @Test
    void vapidPublicKeyPassesThroughWhenConfigured() {
        assertThat(exe(new Subscriptions()).vapidPublicKey()).isEqualTo(PUBLIC_KEY);
    }

    // ---- 测试推送（票 08）：真实密钥 + 环回推送服务 mock ----

    /** 环回 mock 推送服务：固定返回给定状态码（RFC 8030 面的最小仿真）。 */
    static com.sun.net.httpserver.HttpServer loopbackPushService(int status) throws IOException {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    /** 真实 P-256 VAPID 密钥对（base64url；与 .env 生产键无关，仅测加密链）。 */
    static String[] realVapidKeys() throws Exception {
        java.security.KeyPairGenerator gen = java.security.KeyPairGenerator.getInstance("EC", "SunEC");
        gen.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
        java.security.KeyPair pair = gen.generateKeyPair();
        java.security.PublicKey pub = pair.getPublic();
        byte[] raw = pub.getEncoded();   // SPKI；尾 65B = 0x04||X||Y
        byte[] point = java.util.Arrays.copyOfRange(raw, raw.length - 65, raw.length);
        byte[] priv = pair.getPrivate().getEncoded();
        // SunEC PKCS8（纯 SEC1 包装，无公钥段）：inner ECPrivateKey 的 04 20 <priv32>
        byte[] scalar = null;
        for (int i = 0; i + 34 <= priv.length; i++) {
            if (priv[i] == 0x04 && priv[i + 1] == 0x20) {
                scalar = java.util.Arrays.copyOfRange(priv, i + 2, i + 34);
                break;
            }
        }
        if (scalar == null || scalar.length != 32) {
            throw new IllegalStateException("PKCS8 scalar not found");
        }
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return new String[]{enc.encodeToString(point), enc.encodeToString(scalar)};
    }

    @Test
    void sendTestFansOutCleansGoneAndCounts() throws Exception {
        String[] keys = realVapidKeys();
        com.sun.net.httpserver.HttpServer ok = loopbackPushService(201);
        com.sun.net.httpserver.HttpServer gone = loopbackPushService(410);
        try {
            WebPushSender sender = new WebPushSender(keys[0], keys[1], "mailto:t@example.com", 60);
            Subscriptions store = new Subscriptions();
            PushSubscribeCmdExe executor = new PushSubscribeCmdExe(store, sender,
                    new WebPushFanout(store, sender));
            executor.subscribe(7, cmd("http://127.0.0.1:" + ok.getAddress().getPort() + "/push/ok"));
            executor.subscribe(7, cmd("http://127.0.0.1:" + gone.getAddress().getPort() + "/push/gone"));

            com.cosine.stock.client.dto.PushTestVO result = executor.sendTest(7);

            assertThat(result.total()).isEqualTo(2);
            assertThat(result.ok()).isEqualTo(1);       // 201 设备成功
            assertThat(result.failed()).isEqualTo(1);   // 410 设备失效
            // 410 失效订阅顺手清理
            assertThat(store.findByUserId(7L)).hasSize(1);
            assertThat(store.findByUserId(7L).get(0).getEndpoint()).contains("/push/ok");
        } finally {
            ok.stop(0);
            gone.stop(0);
        }
    }

    @Test
    void sendTestWithoutDevicesOrConfigReturnsZeroCounts() {
        assertThat(exe(new Subscriptions()).sendTest(7))
                .isEqualTo(new com.cosine.stock.client.dto.PushTestVO(0, 0, 0));
        Subscriptions store = new Subscriptions();
        WebPushSender unconfigured = new WebPushSender("", "", "mailto:x@example.com", 60);
        new PushSubscribeCmdExe(store, unconfigured,
                new WebPushFanout(store, unconfigured)).subscribe(7,
                cmd("https://push.example.com/dev"));
        assertThat(new PushSubscribeCmdExe(store, unconfigured,
                new WebPushFanout(store, unconfigured)).sendTest(7))
                .isEqualTo(new com.cosine.stock.client.dto.PushTestVO(1, 0, 1));  // 未配置：全失败不抛
    }
}
