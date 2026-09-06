package com.cosine.stock.infrastructure.security;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * user_secrets 加密语义（票09，S3 纯单元）。
 */
class SecretCryptoTest {

    static final String KEY = Base64.getEncoder().encodeToString(new byte[]{
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
            17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32});

    @Test
    void gcmRoundTrip() {
        SecretCrypto crypto = new SecretCrypto(KEY);
        String plaintext = "sk-tickflow-1234567890abcdef";
        SecretCrypto.Encrypted encrypted = crypto.encrypt(plaintext);

        assertThat(encrypted.keyVersion()).isEqualTo(1);
        assertThat(new String(encrypted.ciphertext())).doesNotContain("tickflow");
        assertThat(crypto.decrypt(encrypted)).isEqualTo(plaintext);
    }

    @Test
    void encryptIsRandomizedPerCall() {
        SecretCrypto crypto = new SecretCrypto(KEY);
        SecretCrypto.Encrypted a = crypto.encrypt("same-plaintext");
        SecretCrypto.Encrypted b = crypto.encrypt("same-plaintext");
        assertThat(a.iv()).isNotEqualTo(b.iv());       // 随机 IV
        assertThat(a.ciphertext()).isNotEqualTo(b.ciphertext());
    }

    @Test
    void tamperedCiphertextFailsAuthentication() {
        SecretCrypto crypto = new SecretCrypto(KEY);
        SecretCrypto.Encrypted encrypted = crypto.encrypt("secret-value");
        byte[] tampered = encrypted.ciphertext().clone();
        tampered[0] ^= 0x01;
        assertThatThrownBy(() -> crypto.decrypt(new SecretCrypto.Encrypted(
                tampered, encrypted.iv(), encrypted.authTag(), encrypted.keyVersion())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("解密失败");
    }

    @Test
    void missingMasterKeyFailsWithGuidance() {
        assertThatThrownBy(() -> new SecretCrypto(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_SECRET_MASTER_KEY");
        assertThatThrownBy(() -> new SecretCrypto(Base64.getEncoder().encodeToString(new byte[16])))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 字节");
    }

    @Test
    void maskHidesMiddle() {
        assertThat(SecretCrypto.mask("sk-1234567890abc")).isEqualTo("sk-***abc");
        assertThat(SecretCrypto.mask("short")).isEqualTo("***");
        assertThat(SecretCrypto.mask(null)).isEqualTo("***");
    }
}
