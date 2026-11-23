package com.cosine.stock;

import com.cosine.stock.app.notify.executor.SystemEventBridge;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.math.BigInteger;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import nl.martijndwars.webpush.Utils;

import org.bouncycastle.jce.interfaces.ECPublicKey;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M9-06 S1：Web Push（VAPID）全链路——登录面（subscribe 401/200/形状）→
 * VAPID 公钥下发 → 订阅 fail-closed 校验（NOTIFY-002）→ UNIQUE(endpoint) 幂等
 * upsert → web_push 渠道建入 M3 渠道面（V30 report.subscribe.channels 枚举宽化）→
 * SYSTEM 桥真实分发 → WireMock 假推送服务收到 RFC 8030 请求（TTL/Urgency/
 * Content-Encoding aes128gcm/Authorization vapid）→ RFC 8291 aes128gcm 密文用
 * 浏览器侧同款派生算法解密回环（标题/正文逐字）。
 *
 * <p><b>留证边界</b>：本票后端独立——真实「浏览器通知栏弹出」需要前端 Service
 * Worker（M9 前端页票），此处以假推送服务 + 密文回环替代（协议层全真，仅差 SW）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.notify.webpush.public-key=" + PushSettingsFlowTest.VAPID_PUBLIC,
                "app.notify.webpush.private-key=" + PushSettingsFlowTest.VAPID_PRIVATE,
                "app.notify.webpush.subject=mailto:test@example.com"
        })
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PushSettingsFlowTest {

    /** 仅测试用 VAPID 键对（npx web-push generate-vapid-keys 同款 base64url；勿用于生产）。 */
    static final String VAPID_PUBLIC =
            "BFeOC-XgITYyXQiISr5kfwkHhog1qx_WMTSi1bqzv3ar-9Jc_ovWvygD7uTHQs1y01bsTelJkTF8wF_lBhmUcN0";
    static final String VAPID_PRIVATE = "VHrgsKS8XyX9TvguZq21vv5dzyl9FrI1oSERd_U0sBo";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final WireMockServer PUSH_SERVICE = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
    static final ObjectMapper JSON = new ObjectMapper();
    static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    static final Base64.Decoder B64URL_DECODE = Base64.getUrlDecoder();

    static HttpClient eve;
    static String pushEndpointUrl;
    static String p256dh;
    static String auth;
    static KeyPair userKeys;
    static int portValue;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    SystemEventBridge bridge;

    @BeforeAll
    static void setUp() throws Exception {
        Security.addProvider(new BouncyCastleProvider());
        PUSH_SERVICE.start();
        PUSH_SERVICE.stubFor(post(urlPathEqualTo("/wpush/device-1"))
                .willReturn(aResponse().withStatus(201)));
        // 浏览器订阅密钥材料（真实形态：65B 未压缩点 + 16B auth）
        KeyPairGenerator userGen = KeyPairGenerator.getInstance("ECDH", "BC");
        userGen.initialize(new ECGenParameterSpec("secp256r1"));
        userKeys = userGen.generateKeyPair();
        p256dh = B64URL.encodeToString(Utils.encode(
                (ECPublicKey) userKeys.getPublic()));
        byte[] authBytes = new byte[16];
        new SecureRandom().nextBytes(authBytes);
        auth = B64URL.encodeToString(authBytes);
        pushEndpointUrl = PUSH_SERVICE.baseUrl() + "/wpush/device-1";

        eve = HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    @AfterAll
    static void stopMock() {
        PUSH_SERVICE.stop();
    }

    @BeforeEach
    void capturePort() {
        portValue = port;
    }

    JsonNode call(String method, String path) throws Exception {
        return call(method, path, null);
    }

    JsonNode call(String method, String path, String body) throws Exception {
        return call(eve, method, path, body);
    }

    JsonNode call(HttpClient client, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + portValue + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String responseBody = raw.body();
        boolean jsonBody = responseBody != null && responseBody.trim().startsWith("{");
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":"
                + (jsonBody ? responseBody : "null") + "}");
    }

    @Test
    @Order(1)
    void subscribeRequiresLogin() throws Exception {
        assertThat(call("POST", "/api/settings/push/subscribe",
                "{\"endpoint\":\"" + pushEndpointUrl + "\",\"keys\":{\"p256dh\":\"" + p256dh
                        + "\",\"auth\":\"" + auth + "\"}}").get("status").asInt()).isEqualTo(401);
        assertThat(call("GET", "/api/settings/push/vapid-public").get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void registerAndLogin() throws Exception {
        assertThat(call("POST", "/api/auth/register",
                "{\"username\":\"eve\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call("POST", "/api/auth/login",
                "{\"username\":\"eve\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(3)
    void vapidPublicKeyIsServedToLoggedInUser() throws Exception {
        JsonNode response = call("GET", "/api/settings/push/vapid-public");
        assertThat(response.get("status").asInt()).isEqualTo(200);
        assertThat(response.at("/body/data").asText()).isEqualTo(PushSettingsFlowTest.VAPID_PUBLIC);
    }

    @Test
    @Order(4)
    void subscribeStoresSubscriptionAndRejectsInvalidPayloads() throws Exception {
        // fail-closed：非环回 http 端点拒（RFC 8030 要求 https）
        JsonNode badEndpoint = call("POST", "/api/settings/push/subscribe",
                "{\"endpoint\":\"http://push.example.com/dev\",\"keys\":{\"p256dh\":\"" + p256dh
                        + "\",\"auth\":\"" + auth + "\"}}");
        assertThat(badEndpoint.get("status").asInt()).isEqualTo(400);
        assertThat(badEndpoint.at("/body/errCode").asText()).isEqualTo("NOTIFY-002");

        // fail-closed：auth 长度错（非 16B）
        JsonNode badAuth = call("POST", "/api/settings/push/subscribe",
                "{\"endpoint\":\"" + pushEndpointUrl + "\",\"keys\":{\"p256dh\":\"" + p256dh
                        + "\",\"auth\":\"" + B64URL.encodeToString(new byte[8]) + "\"}}");
        assertThat(badAuth.get("status").asInt()).isEqualTo(400);
        assertThat(badAuth.at("/body/errCode").asText()).isEqualTo("NOTIFY-002");

        // 合法订阅（环回 http 放行 WireMock 假推送服务）→ 200 + 形状
        JsonNode created = call("POST", "/api/settings/push/subscribe",
                "{\"endpoint\":\"" + pushEndpointUrl + "\",\"keys\":{\"p256dh\":\"" + p256dh
                        + "\",\"auth\":\"" + auth + "\"}}");
        assertThat(created.get("status").asInt()).isEqualTo(200);
        assertThat(created.at("/body/data/id").asLong()).isPositive();
        assertThat(created.at("/body/data/endpoint").asText()).isEqualTo(pushEndpointUrl);
        assertThat(created.at("/body/data").toString()).doesNotContain(p256dh);   // 密钥不回显

        // 同端点重复订阅幂等（同一行）
        JsonNode again = call("POST", "/api/settings/push/subscribe",
                "{\"endpoint\":\"" + pushEndpointUrl + "\",\"keys\":{\"p256dh\":\"" + p256dh
                        + "\",\"auth\":\"" + auth + "\"}}");
        assertThat(again.at("/body/data/id").asLong()).isEqualTo(created.at("/body/data/id").asLong());
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM push_subscriptions", Integer.class);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    @Order(5)
    void webPushChannelJoinsM3DispatchFaceAndReallyDelivers() throws Exception {
        long userId = jdbc.queryForObject(
                "SELECT id FROM users WHERE username = 'eve'", Long.class);
        long subscriptionId = jdbc.queryForObject(
                "SELECT id FROM push_subscriptions LIMIT 1", Long.class);

        // web_push 渠道（config 为空——V30 定义面）建入 M3 渠道 CRUD
        JsonNode channel = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"my-phone\",\"channel_type\":\"web_push\",\"config\":{},\"enabled\":true}");
        assertThat(channel.get("status").asInt()).isEqualTo(200);
        long channelId = channel.at("/body/data/id").asLong();

        // SYSTEM 路由 → web_push 渠道
        JsonNode route = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"SYSTEM\",\"channel_ids\":[" + channelId + "]}");
        assertThat(route.get("status").asInt()).isEqualTo(200);

        // V30 定义面：日报渠道偏好合法值集已含 web_push
        Integer channelsPref = jdbc.queryForObject(
                "SELECT count(*) FROM config_definitions WHERE config_key = 'report.subscribe.channels' "
                        + "AND validation_rule LIKE '%web_push%'", Integer.class);
        assertThat(channelsPref).isEqualTo(1);

        // SYSTEM 桥真实分发 → WireMock 假推送服务收到 RFC 8030 请求
        jdbc.update("""
                INSERT INTO audit_logs (user_id, action, detail)
                VALUES (NULL, 'QUALITY_ALERT', '{"alert":"webpush-flow-evidence"}')
                """);
        int dispatched = bridge.flushNewAlerts();
        assertThat(dispatched).isEqualTo(1);

        var requests = PUSH_SERVICE.findAll(postRequestedFor(urlPathEqualTo("/wpush/device-1")));
        assertThat(requests).hasSize(1);
        var request = requests.get(0);
        assertThat(request.getHeader("Content-Encoding")).isEqualTo("aes128gcm");
        assertThat(request.getHeader("TTL")).isEqualTo("3600");
        assertThat(request.getHeader("Urgency")).isEqualTo("normal");
        assertThat(request.getHeader("Authorization")).startsWith("vapid t=");
        assertThat(request.getHeader("Authorization")).contains(", k=" + PushSettingsFlowTest.VAPID_PUBLIC);

        // RFC 8291 aes128gcm 密文解密回环（浏览器侧同款派生算法；标题/正文逐字）
        byte[] body = request.getBody();
        assertThat(body).isNotNull();
        String payload = decryptAes128Gcm(body);
        JsonNode message = JSON.readTree(payload);
        assertThat(message.get("title").asText()).isEqualTo("数据质量告警");
        assertThat(message.get("message").asText()).contains("webpush-flow-evidence");

        // 路由行/订阅行留存（不影响既有渠道面）
        assertThat(subscriptionId).isPositive();
        assertThat(channelId).isPositive();
        assertThat(userId).isPositive();
    }

    @Test
    @Order(6)
    void testEndpointFansOutToDevice() throws Exception {
        // 票 08 闭环：POST /api/settings/push/test → 扇出小结 + WireMock 收到第二条
        // RFC 8030 请求，密文解出「量化工作台」测试标题（同一解密回环）
        JsonNode result = call("POST", "/api/settings/push/test");
        assertThat(result.get("status").asInt()).isEqualTo(200);
        assertThat(result.at("/body/data/total").asInt()).isEqualTo(1);
        assertThat(result.at("/body/data/ok").asInt()).isEqualTo(1);
        assertThat(result.at("/body/data/failed").asInt()).isEqualTo(0);

        var requests = PUSH_SERVICE.findAll(postRequestedFor(urlPathEqualTo("/wpush/device-1")));
        assertThat(requests).hasSize(2);   // Order(5) 渠道分发 1 条 + 本用例 1 条
        String payload = decryptAes128Gcm(requests.get(1).getBody());
        JsonNode message = JSON.readTree(payload);
        assertThat(message.get("title").asText()).isEqualTo("量化工作台");
        assertThat(message.get("message").asText()).contains("测试推送");
        // 推送载荷是 PushDispatch 的 RFC 8291 体（{title,message,eventType,path}），
        // 与 REST 契约不同族——push-sw.js 按 eventType 读，这里保持 camelCase 才对
        assertThat(message.get("eventType").asText()).isEqualTo("SYSTEM");
    }

    // ---- RFC 8291 aes128gcm 手动解密（与 WebPushSenderTest 同款；浏览器侧视角） ----

    static String decryptAes128Gcm(byte[] body) throws Exception {
        byte[] salt = Arrays.copyOfRange(body, 0, 16);
        int idlen = body[20] & 0xff;
        byte[] serverPub = Arrays.copyOfRange(body, 21, 21 + idlen);
        byte[] ciphertext = Arrays.copyOfRange(body, 21 + idlen, body.length);

        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec("secp256r1"));
        var spec = params.getParameterSpec(ECParameterSpec.class);
        var point = new ECPoint(
                new BigInteger(1, Arrays.copyOfRange(serverPub, 1, 33)),
                new BigInteger(1, Arrays.copyOfRange(serverPub, 33, 65)));
        PublicKey serverKey = KeyFactory.getInstance("ECDH", "BC")
                .generatePublic(new ECPublicKeySpec(point, spec));

        KeyAgreement agreement = KeyAgreement.getInstance("ECDH", "BC");
        agreement.init(userKeys.getPrivate());
        agreement.doPhase(serverKey, true);
        byte[] ecdhSecret = agreement.generateSecret();

        byte[] userPub = Utils.encode((ECPublicKey)
                Utils.loadPublicKey(p256dh));
        byte[] ikm = hkdf(B64URL_DECODE.decode(auth), ecdhSecret,
                concat("WebPush: info".getBytes(StandardCharsets.UTF_8), new byte[]{0},
                        userPub, serverPub), 32);
        byte[] contentKey = hkdf(salt, ikm,
                "Content-Encoding: aes128gcm\u0000".getBytes(StandardCharsets.UTF_8), 16);
        byte[] nonce = hkdf(salt, ikm,
                "Content-Encoding: nonce\u0000".getBytes(StandardCharsets.UTF_8), 12);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(contentKey, "AES"),
                new GCMParameterSpec(128, nonce));   // 单记录 seq=0：IV=nonce
        byte[] plain = cipher.doFinal(ciphertext);
        return new String(plain, 0, plain.length - 1, StandardCharsets.UTF_8);   // 去填充分隔符
    }

    static byte[] concat(byte[]... arrays) {
        int total = 0;
        for (byte[] array : arrays) {
            total += array.length;
        }
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] array : arrays) {
            System.arraycopy(array, 0, out, pos, array.length);
            pos += array.length;
        }
        return out;
    }

    static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int length) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt.length == 0 ? new byte[32] : salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int pos = 0;
        byte counter = 1;
        while (pos < length) {
            mac.update(t);
            mac.update(info);
            mac.update(counter++);
            t = mac.doFinal();
            int n = Math.min(t.length, length - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        return out;
    }
}
