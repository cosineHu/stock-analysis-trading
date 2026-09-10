package com.cosine.stock.infrastructure.notify.webpush;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import nl.martijndwars.webpush.Utils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M9-06：VAPID ES256 签名器自签自验——JWS 结构（header {typ:JWT,alg:ES256} +
 * claims 稳定拼接 + 64B 裸 r||s 签名）、P1363 公钥验签通过、篡改即拒。
 */
class VapidSignerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Decoder B64URL = Base64.getUrlDecoder();

    private static KeyPair keyPair;

    @BeforeAll
    static void generateKeyPair() throws Exception {
        Security.addProvider(new BouncyCastleProvider());
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", "BC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        keyPair = generator.generateKeyPair();
    }

    static Map<String, Object> claims(long exp) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("aud", "https://fcm.googleapis.com");
        claims.put("exp", String.valueOf(exp));
        claims.put("sub", "mailto:admin@example.com");
        return claims;
    }

    @Test
    void serializesTypAlgHeaderAndClaimsWithVerifiableSignature() throws Exception {
        VapidSigner signer = new VapidSigner();
        String token = signer.serialize(Map.of(), claims(1_700_000_000_000L),
                (java.security.interfaces.ECPrivateKey) keyPair.getPrivate());

        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);

        JsonNode header = JSON.readTree(B64URL.decode(parts[0]));
        assertThat(header.get("typ").asText()).isEqualTo("JWT");
        assertThat(header.get("alg").asText()).isEqualTo("ES256");

        JsonNode parsedClaims = JSON.readTree(B64URL.decode(parts[1]));
        assertThat(parsedClaims.get("aud").asText()).isEqualTo("https://fcm.googleapis.com");
        assertThat(parsedClaims.get("exp").asText()).isEqualTo("1700000000000");
        assertThat(parsedClaims.get("sub").asText()).isEqualTo("mailto:admin@example.com");

        // 签名 = 64B 裸 r||s（P1363；非 DER——DER 首字节恒 0x30，此处排除形态回归）
        byte[] signature = B64URL.decode(parts[2]);
        assertThat(signature).hasSize(64);
        assertThat(signature[0]).isNotEqualTo((byte) 0x30);

        // 自签自验：P1363 公钥验签通过
        assertThat(VapidSigner.verify(token, (ECPublicKey) keyPair.getPublic())).isTrue();
    }

    @Test
    void signatureCoversSigningInputSoTamperingBreaksVerification() throws Exception {
        VapidSigner signer = new VapidSigner();
        String token = signer.serialize(Map.of(), claims(42L),
                (java.security.interfaces.ECPrivateKey) keyPair.getPrivate());
        int split = token.lastIndexOf('.');

        // 换一对密钥 → 验签失败（他人不可伪造）
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", "BC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair other = generator.generateKeyPair();
        assertThat(VapidSigner.verify(token, (ECPublicKey) other.getPublic())).isFalse();

        // 篡改签名段中间一个 base64 字符（非末位——末位含解码忽略位）→ 验签失败
        String tamperedSig = token.substring(0, split + 2)
                + (token.charAt(split + 2) == 'A' ? 'B' : 'A')
                + token.substring(split + 3);
        assertThat(VapidSigner.verify(tamperedSig, (ECPublicKey) keyPair.getPublic())).isFalse();

        // 篡改 header 段一个字符（签名输入改变）→ 验签失败
        String tamperedHeader = (token.charAt(0) == 'e' ? 'f' : 'e') + token.substring(1);
        assertThat(VapidSigner.verify(tamperedHeader, (ECPublicKey) keyPair.getPublic())).isFalse();
    }

    @Test
    void signMatchesJdkP1363VerificationPath() throws Exception {
        // 交叉验证：本签名器的签名可用裸 JDK Signature P1363 验签（不依赖库内部实现）
        VapidSigner signer = new VapidSigner();
        byte[] signature = signer.sign("abc.def",
                (java.security.interfaces.ECPrivateKey) keyPair.getPrivate());
        Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
        verifier.initVerify(keyPair.getPublic());
        verifier.update("abc.def".getBytes(StandardCharsets.UTF_8));
        assertThat(verifier.verify(signature)).isTrue();
    }

    @Test
    void libraryKeyRoundTripKeepsBase64UrlMaterialUsable() throws Exception {
        // 配置面密钥材料（base64url）经库 BC 后端解析往返无损（WebPushSender 构建路径）
        String publicBase64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Utils.encode((org.bouncycastle.jce.interfaces.ECPublicKey) keyPair.getPublic()));
        String privateBase64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Utils.encode((org.bouncycastle.jce.interfaces.ECPrivateKey) keyPair.getPrivate()));
        assertThat(publicBase64).doesNotContain("=", "+", "/");
        assertThat(privateBase64).doesNotContain("=", "+", "/");
        assertThat(Utils.loadPublicKey(publicBase64)).isNotNull();
        assertThat(Utils.loadPrivateKey(privateBase64)).isNotNull();
    }
}
