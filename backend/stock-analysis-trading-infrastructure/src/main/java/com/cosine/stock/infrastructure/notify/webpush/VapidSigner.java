package com.cosine.stock.infrastructure.notify.webpush;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.Signature;
import java.security.SignatureException;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

import nl.martijndwars.webpush.jwt.JwtFactory;

/**
 * VAPID 令牌签名器（票 M9-06）：RFC 8292 ES256 JWT，实现 webpush 库的可插拔
 * {@link JwtFactory} 接缝（header/claims 由库按 RFC 装配——aud=endpoint origin、
 * exp=+12h、sub=mailto 主题；本类只负责签名这一件事）。
 *
 * <p><b>选型结论（票面要求先调研后实现）</b>：库选 {@code dev.blanke.webpush:webpush:6.1.3}
 * （web-push-libs/webpush-java 的社区续维护版，Maven Central 在架；候选
 * {@code nl.martijndwars:web-push:5.1.2} 为原仓旧线——JWT 硬绑 jose4j 且拖
 * async-http-client，{@code com.interaso:webpush} 拖 Kotlin 运行时，均弃）。
 * RFC 8291 aes128gcm 加密是互操作重灾区，交给库；JWT 签名自写（约 70 行），
 * 自写代码总量压在 300 行红线内。JDK25 兼容性实测：JWT 自签自验 + 库加密→手动
 * RFC 8291 解密回环 + 201 请求形状全过。
 *
 * <p><b>签名实现</b>：{@code SHA256withECDSA}（锚定 BC provider——SunEC 的
 * P1363 变体对 BC KeyFactory 产出的私钥存在兼容性坑，KeyPairGenerator 产的键能用、
 * loadPrivateKey 产的键被拒）产出 DER，再解码为 JWS 要求的 64 字节裸 r||s（P1363）；
 * 验签反向：裸 r||s 重建 DER。这正是 jose4j/nimbus 等成熟 JWS 库的内部做法。
 *
 * <p>JWS 紧凑序列化 = b64url(header) + "." + b64url(claims) + "." + b64url(sig)，
 * header 固定 {@code {"typ":"JWT","alg":"ES256"}}（RFC 8292 §4）。
 */
public final class VapidSigner implements JwtFactory {

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64URL_DECODE = Base64.getUrlDecoder();
    /** ES256 JWS 签名固定 64 字节（r、s 各 32 字节大端）。 */
    static final int ES256_SIG_LENGTH = 64;

    private static final String HEADER_JSON = "{\"typ\":\"JWT\",\"alg\":\"ES256\"}";

    /** claims 按 key 排序拼接（RFC 7515 不要求有序，排序只为断言稳定）。 */
    @Override
    public String serialize(Map<String, Object> headers, Map<String, Object> claims,
                            ECPrivateKey privateKey) {
        if (privateKey == null) {
            throw new IllegalArgumentException("VAPID private key missing");
        }
        StringBuilder claimsJson = new StringBuilder("{");
        new TreeMap<>(claims).forEach((name, value) -> {
            if (claimsJson.length() > 1) {
                claimsJson.append(',');
            }
            claimsJson.append(quote(name)).append(':');
            if (value instanceof Number) {
                claimsJson.append(value);
            } else {
                claimsJson.append(quote(String.valueOf(value)));
            }
        });
        claimsJson.append('}');
        String signingInput = B64URL.encodeToString(HEADER_JSON.getBytes(StandardCharsets.UTF_8))
                + "." + B64URL.encodeToString(claimsJson.toString().getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + B64URL.encodeToString(sign(signingInput, privateKey));
    }

    /** ES256 签名 → 64B 裸 r||s（DER 解码）；异常包装为 IllegalStateException（无降级面）。 */
    byte[] sign(String signingInput, ECPrivateKey privateKey) {
        byte[] der;
        try {
            Signature signer = Signature.getInstance("SHA256withECDSA", "BC");
            signer.initSign(privateKey);
            signer.update(signingInput.getBytes(StandardCharsets.UTF_8));
            der = signer.sign();
        } catch (NoSuchAlgorithmException | NoSuchProviderException | InvalidKeyException
                 | SignatureException e) {
            throw new IllegalStateException("vapid jwt sign failed: " + e.getMessage(), e);
        }
        byte[] raw = derToP1363(der);
        if (raw == null) {
            throw new IllegalStateException("vapid jwt sign failed: 非 ES256 DER 签名形态");
        }
        return raw;
    }

    /** 供单测自签自验：裸 r||s 重建 DER → BC 验签（与签名同 provider 族）。 */
    static boolean verify(String token, ECPublicKey publicKey) {
        int split = token.lastIndexOf('.');
        if (split < 0) {
            return false;
        }
        byte[] raw;
        try {
            raw = B64URL_DECODE.decode(token.substring(split + 1));
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (raw.length != ES256_SIG_LENGTH) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA", "BC");
            verifier.initVerify(publicKey);
            verifier.update(token.substring(0, split).getBytes(StandardCharsets.UTF_8));
            return verifier.verify(p1363ToDer(raw));
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /** DER SEQUENCE{INTEGER r, INTEGER s} → 32+32 裸 r||s（非 ECDSA-Sig 形态返回 null）。 */
    static byte[] derToP1363(byte[] der) {
        int pos = 0;
        if (der.length < 2 || der[pos] != 0x30) {
            return null;
        }
        pos = 2;   // 短形长度（ES256 DER 恒 ≤ 72 字节，长形不出现；出现即拒绝）
        if ((der[1] & 0x80) != 0 || pos >= der.length || der[pos] != 0x02) {
            return null;
        }
        int rLen = der[pos + 1] & 0xff;
        byte[] r = strippedValue(Arrays.copyOfRange(der, pos + 2, pos + 2 + rLen));
        int sHead = pos + 2 + rLen;
        if (sHead + 2 > der.length || der[sHead] != 0x02) {
            return null;
        }
        int sLen = der[sHead + 1] & 0xff;
        byte[] s = strippedValue(Arrays.copyOfRange(der, sHead + 2, sHead + 2 + sLen));
        if (r.length > 32 || s.length > 32) {
            return null;   // 非 P-256 签名形态（防御性）
        }
        byte[] out = new byte[ES256_SIG_LENGTH];
        System.arraycopy(r, 0, out, 32 - r.length, r.length);
        System.arraycopy(s, 0, out, ES256_SIG_LENGTH - s.length, s.length);
        return out;
    }

    /** 32+32 裸 r||s → 最小 DER SEQUENCE（前导零剥离 + 负数防 0x00 填充）。 */
    static byte[] p1363ToDer(byte[] raw) {
        byte[] r = integerDer(strippedValue(Arrays.copyOfRange(raw, 0, 32)));
        byte[] s = integerDer(strippedValue(Arrays.copyOfRange(raw, 32, 64)));
        byte[] out = new byte[2 + r.length + s.length];
        out[0] = 0x30;
        out[1] = (byte) (r.length + s.length);
        System.arraycopy(r, 0, out, 2, r.length);
        System.arraycopy(s, 0, out, 2 + r.length, s.length);
        return out;
    }

    /** 整数值域剥离前导零（保留最后一个字节，全零值归一为单 0x00）。 */
    private static byte[] strippedValue(byte[] value) {
        int start = 0;
        while (start < value.length - 1 && value[start] == 0) {
            start++;
        }
        return Arrays.copyOfRange(value, start, value.length);
    }

    /** 裸整数值 → DER TLV（高位为负时补 0x00 防符号误读）。 */
    private static byte[] integerDer(byte[] body) {
        boolean negative = (body[0] & 0x80) != 0;
        byte[] content = new byte[body.length + (negative ? 1 : 0)];
        if (negative) {
            content[0] = 0x00;
        }
        System.arraycopy(body, 0, content, content.length - body.length, body.length);
        byte[] out = new byte[content.length + 2];
        out[0] = 0x02;
        out[1] = (byte) content.length;
        System.arraycopy(content, 0, out, 2, content.length);
        return out;
    }

    /** 极简 JSON 字符串引用（claims 值域受控：aud origin / sub mailto / exp 数字，零注入面）。 */
    private static String quote(String raw) {
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
