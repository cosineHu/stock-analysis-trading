package com.cosine.stock.infrastructure.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 用户密钥加密（§9.4/§12.2）：AES-256-GCM。
 * 主密钥从 env APP_SECRET_MASTER_KEY 注入（base64 编码的 32 字节），不入库；
 * 密文携带 key_version，为轮换预留（旧密钥保留可解密，轮换任务后续里程碑）。
 */
@Component
public class SecretCrypto {

    static final int GCM_TAG_BITS = 128;
    static final int IV_BYTES = 12;
    private static final String TRANSFORM = "AES/GCM/NoPadding";

    private final SecretKey key;
    private final int keyVersion;

    public SecretCrypto(@Value("${app.secret.master-key:}") String masterKeyBase64) {
        String trimmed = masterKeyBase64 == null ? "" : masterKeyBase64.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalStateException(
                    "user_secrets 主密钥未配置：请设置环境变量 APP_SECRET_MASTER_KEY"
                            + "（base64 编码的 32 字节，可用 `openssl rand -base64 32` 生成；"
                            + "本地开发可用 application.yaml 的 dev 默认值）");
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("APP_SECRET_MASTER_KEY 不是合法 base64", e);
        }
        if (raw.length != 32) {
            throw new IllegalStateException("APP_SECRET_MASTER_KEY 须为 32 字节（256 位），实际 " + raw.length);
        }
        this.key = new SecretKeySpec(raw, "AES");
        this.keyVersion = 1;
    }

    public record Encrypted(byte[] ciphertext, byte[] iv, byte[] authTag, int keyVersion) {
    }

    public Encrypted encrypt(String plaintext) {
        try {
            byte[] iv = new byte[IV_BYTES];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORM);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] combined = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            // GCM 输出 = 密文 || tag（tag 在尾部的 GCM_TAG_BITS/8 字节）
            int tagOffset = combined.length - (GCM_TAG_BITS / 8);
            byte[] ciphertext = new byte[tagOffset];
            byte[] tag = new byte[GCM_TAG_BITS / 8];
            System.arraycopy(combined, 0, ciphertext, 0, tagOffset);
            System.arraycopy(combined, tagOffset, tag, 0, tag.length);
            return new Encrypted(ciphertext, iv, tag, keyVersion);
        } catch (Exception e) {
            throw new IllegalStateException("密钥加密失败", e);
        }
    }

    public String decrypt(Encrypted encrypted) {
        if (encrypted.keyVersion() != keyVersion) {
            throw new IllegalStateException(
                    "不支持的密钥版本：" + encrypted.keyVersion() + "（当前 " + keyVersion + "）");
        }
        try {
            byte[] combined = ByteBuffer
                    .allocate(encrypted.ciphertext().length + encrypted.authTag().length)
                    .put(encrypted.ciphertext())
                    .put(encrypted.authTag())
                    .array();
            Cipher cipher = Cipher.getInstance(TRANSFORM);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, encrypted.iv()));
            return new String(cipher.doFinal(combined), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("密钥解密失败（密文损坏或主密钥不匹配）", e);
        }
    }

    /** 查询接口的脱敏掩码（sk-***abc 形态）。 */
    public static String mask(String plaintext) {
        if (plaintext == null || plaintext.length() <= 8) {
            return "***";
        }
        return plaintext.substring(0, 3) + "***" + plaintext.substring(plaintext.length() - 3);
    }
}
