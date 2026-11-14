package com.cosine.stock.infrastructure.notify.webpush;

import com.sun.net.httpserver.HttpServer;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import nl.martijndwars.webpush.Utils;

import org.bouncycastle.jce.interfaces.ECPrivateKey;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M9-06：WebPushSender 全链路单测——本仓 VapidSigner + webpush 库加密 + JDK
 * HttpClient 投递到本地 HTTP 端点（替代推送服务）：请求形状（TTL/Urgency/
 * Content-Encoding/Authorization vapid）+ RFC 8291 aes128gcm 密文用浏览器侧同款
 * 派生算法手动解密回环；未配置/坏密钥静默不抛（渠道跳过语义）。
 */
class WebPushSenderTest {

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64URL_DECODE = Base64.getUrlDecoder();

    static HttpServer server;
    static final ConcurrentLinkedQueue<String> headers = new ConcurrentLinkedQueue<>();
    static final ConcurrentLinkedQueue<byte[]> bodies = new ConcurrentLinkedQueue<>();
    static volatile int respondStatus = 201;

    static KeyPair vapidKeys;
    static KeyPair userKeys;
    static byte[] userAuth;

    @BeforeAll
    static void setUp() throws Exception {
        Security.addProvider(new BouncyCastleProvider());
        KeyPairGenerator vapidGen = KeyPairGenerator.getInstance("EC", "BC");
        vapidGen.initialize(new ECGenParameterSpec("secp256r1"));
        vapidKeys = vapidGen.generateKeyPair();

        KeyPairGenerator userGen = KeyPairGenerator.getInstance("ECDH", "BC");
        userGen.initialize(new ECGenParameterSpec("secp256r1"));
        userKeys = userGen.generateKeyPair();
        userAuth = new byte[16];
        new SecureRandom().nextBytes(userAuth);

        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/push", exchange -> {
            headers.clear();
            bodies.clear();
            exchange.getRequestHeaders().forEach((name, values) ->
                    headers.add(name.toLowerCase() + "=" + values.get(0)));
            bodies.add(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(respondStatus, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterAll
    static void tearDown() {
        server.stop(0);
    }

    static String vapidPublicBase64() {
        return B64URL.encodeToString(
                Utils.encode((org.bouncycastle.jce.interfaces.ECPublicKey) vapidKeys.getPublic()));
    }

    static String vapidPrivateBase64() {
        return B64URL.encodeToString(
                Utils.encode((ECPrivateKey) vapidKeys.getPrivate()));
    }

    static String userP256dhBase64() {
        return B64URL.encodeToString(
                Utils.encode((org.bouncycastle.jce.interfaces.ECPublicKey) userKeys.getPublic()));
    }

    static String userAuthBase64() {
        return B64URL.encodeToString(userAuth);
    }

    static WebPushSender configuredSender() {
        return new WebPushSender(vapidPublicBase64(), vapidPrivateBase64(),
                "mailto:admin@example.com", 3600);
    }

    @Test
    void deliversEncryptedPayloadWithVapidHeaders() throws Exception {
        respondStatus = 201;
        headers.clear();
        bodies.clear();
        WebPushSender sender = configuredSender();
        assertThat(sender.configured()).isTrue();
        assertThat(sender.publicKey()).isEqualTo(vapidPublicBase64());

        String payload = "{\"title\":\"告警\",\"message\":\" monitors hit\"}";
        WebPushSender.PushResult result = sender.send(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/push",
                userP256dhBase64(), userAuthBase64(), payload);

        assertThat(result.ok()).as("error=%s", result.error()).isTrue();
        assertThat(result.statusCode()).isEqualTo(201);

        // RFC 8030 请求形状（aes128gcm 编码 + VAPID 授权 + TTL/Urgency）
        assertThat(headers).contains("content-encoding=aes128gcm");
        assertThat(headers).contains("content-type=application/octet-stream");
        assertThat(headers).contains("ttl=3600");
        assertThat(headers).contains("urgency=normal");
        assertThat(headers.stream().filter(h -> h.startsWith("authorization=vapid t=")).findFirst())
                .as("VAPID JWT 授权头").isPresent();
        assertThat(headers.stream().filter(h -> h.startsWith("crypto-key=p256ecdsa=")).findFirst())
                .as("VAPID 公钥头").isPresent();

        // RFC 8291 aes128gcm 密文 → 浏览器侧同款派生算法解密回环
        byte[] body = bodies.poll();
        assertThat(body).isNotNull();
        assertThat(decryptAes128Gcm(body)).isEqualTo(payload);
    }

    @Test
    void fourTenIsReportedAsFailedDeliveryWithStatus() {
        // RFC 8030：失效订阅 410 —— ok=false 且带状态码（调用方据此清理订阅行）
        respondStatus = 410;
        try {
            WebPushSender sender = configuredSender();
            WebPushSender.PushResult result = sender.send(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/push",
                    userP256dhBase64(), userAuthBase64(), "{}");
            assertThat(result.ok()).isFalse();
            assertThat(result.statusCode()).as("status; error=%s", result.error()).isEqualTo(410);
        } finally {
            respondStatus = 201;
        }
    }

    @Test
    void unconfiguredSenderSkipsSilently() {
        WebPushSender sender = new WebPushSender("", "", "mailto:x@example.com", 60);
        assertThat(sender.configured()).isFalse();
        assertThat(sender.publicKey()).isEmpty();
        WebPushSender.PushResult result = sender.send(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/push",
                userP256dhBase64(), userAuthBase64(), "{}");
        assertThat(result.ok()).isFalse();
        assertThat(result.statusCode()).isNull();
        assertThat(result.error()).contains("未配置");
    }

    @Test
    void malformedKeyMaterialSkipsSilentlyWithoutThrowing() {
        WebPushSender sender = new WebPushSender("not-base64url!!", vapidPrivateBase64(),
                "mailto:x@example.com", 60);
        assertThat(sender.configured()).isTrue();
        WebPushSender.PushResult result = sender.send(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/push",
                userP256dhBase64(), userAuthBase64(), "{}");
        assertThat(result.ok()).isFalse();
        assertThat(result.statusCode()).isNull();
        assertThat(result.error()).isNotBlank();
    }

    // ---- RFC 8291 aes128gcm 手动解密（浏览器侧视角；服务器密钥材料取自 aes128gcm 头） ----

    static String decryptAes128Gcm(byte[] body) throws Exception {
        byte[] salt = Arrays.copyOfRange(body, 0, 16);
        int idlen = body[20] & 0xff;
        byte[] serverPub = Arrays.copyOfRange(body, 21, 21 + idlen);
        byte[] ciphertext = Arrays.copyOfRange(body, 21 + idlen, body.length);

        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
        ECPoint point = decodePoint(serverPub);
        PublicKey serverKey = KeyFactory.getInstance("ECDH", "BC")
                .generatePublic(new ECPublicKeySpec(point, spec));

        KeyAgreement agreement = KeyAgreement.getInstance("ECDH", "BC");
        agreement.init(userKeys.getPrivate());
        agreement.doPhase(serverKey, true);
        byte[] ecdhSecret = agreement.generateSecret();

        byte[] userPub = Utils.encode(
                (org.bouncycastle.jce.interfaces.ECPublicKey) userKeys.getPublic());
        byte[] ikm = hkdf(userAuth, ecdhSecret,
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
        return new String(plain, 0, plain.length - 1, StandardCharsets.UTF_8);   // 去填充分隔符 0x02
    }

    static ECPoint decodePoint(byte[] encoded) {
        assertThat(encoded[0]).isEqualTo((byte) 0x04);
        int fieldLen = (encoded.length - 1) / 2;
        return new ECPoint(
                new BigInteger(1, Arrays.copyOfRange(encoded, 1, 1 + fieldLen)),
                new BigInteger(1, Arrays.copyOfRange(encoded, 1 + fieldLen, encoded.length)));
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
