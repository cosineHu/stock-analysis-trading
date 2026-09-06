package com.cosine.stock.infrastructure.storage.setting;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * 用户密钥（user_secrets）：AES-256-GCM 密文 + key_version（§9.4/§12.2）。
 * 明文仅在调用 provider 的瞬间于内存解密。
 */
@Table("user_secrets")
public class UserSecretEntity {

    @Id
    private Long id;
    private final Long userId;
    private final String provider;
    private final byte[] ciphertext;
    private final byte[] iv;
    private final byte[] authTag;
    private final int keyVersion;
    private Instant updatedAt;

    public UserSecretEntity(Long userId, String provider, byte[] ciphertext, byte[] iv, byte[] authTag, int keyVersion) {
        this.userId = userId;
        this.provider = provider;
        this.ciphertext = ciphertext;
        this.iv = iv;
        this.authTag = authTag;
        this.keyVersion = keyVersion;
        this.updatedAt = Instant.now();
    }

    @PersistenceCreator
    UserSecretEntity(Long id, Long userId, String provider, byte[] ciphertext, byte[] iv,
                     byte[] authTag, int keyVersion, Instant updatedAt) {
        this.id = id;
        this.userId = userId;
        this.provider = provider;
        this.ciphertext = ciphertext;
        this.iv = iv;
        this.authTag = authTag;
        this.keyVersion = keyVersion;
        this.updatedAt = updatedAt;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getProvider() {
        return provider;
    }

    public byte[] getCiphertext() {
        return ciphertext;
    }

    public byte[] getIv() {
        return iv;
    }

    public byte[] getAuthTag() {
        return authTag;
    }

    public int getKeyVersion() {
        return keyVersion;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    /** 重新加密后替换密文（保留 id 走 update，维持 UNIQUE(user_id, provider)）。 */
    public UserSecretEntity replaceCiphertext(byte[] newCiphertext, byte[] newIv, byte[] newAuthTag, int newKeyVersion) {
        return new UserSecretEntity(id, userId, provider, newCiphertext, newIv, newAuthTag, newKeyVersion, Instant.now());
    }
}
