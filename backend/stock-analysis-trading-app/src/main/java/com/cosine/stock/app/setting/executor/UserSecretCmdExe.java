package com.cosine.stock.app.setting.executor;

import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.setting.UserSecretEntity;
import com.cosine.stock.infrastructure.storage.setting.UserSecretRepository;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 用户密钥存取（票09）：AES-256-GCM 加密落库、API 只回掩码、读写入审计。
 */
@Component
public class UserSecretCmdExe implements UserSecretProvider {

    private final UserSecretRepository secrets;
    private final SecretCrypto crypto;
    private final AuditLogRepository auditLogRepository;

    public UserSecretCmdExe(UserSecretRepository secrets, SecretCrypto crypto,
                            AuditLogRepository auditLogRepository) {
        this.secrets = secrets;
        this.crypto = crypto;
        this.auditLogRepository = auditLogRepository;
    }

    /** 存储（或按 provider 覆盖）密钥；返回掩码。 */
    public String store(long userId, String provider, String plaintext) {
        SecretCrypto.Encrypted encrypted = crypto.encrypt(plaintext);
        UserSecretEntity saved = secrets.findByUserIdAndProvider(userId, provider)
                .map(existing -> existing.replaceCiphertext(
                        encrypted.ciphertext(), encrypted.iv(), encrypted.authTag(), encrypted.keyVersion()))
                .orElseGet(() -> new UserSecretEntity(userId, provider,
                        encrypted.ciphertext(), encrypted.iv(), encrypted.authTag(), encrypted.keyVersion()));
        secrets.save(saved);
        auditLogRepository.save(new AuditLog(userId, "SECRET_WRITE",
                "{\"provider\":\"" + sanitize(provider) + "\"}"));
        return SecretCrypto.mask(plaintext);
    }

    /** 掩码查询（审计后经内存解密取形；掩码本身不泄露明文）。 */
    public Optional<String> masked(long userId, String provider) {
        Optional<String> mask = plainValue(userId, provider).map(SecretCrypto::mask);
        if (mask.isPresent()) {
            auditLogRepository.save(new AuditLog(userId, "SECRET_READ",
                    "{\"provider\":\"" + sanitize(provider) + "\"}"));
        }
        return mask;
    }

    /** 删除密钥（配置删除时清理孤儿密文；审计 SECRET_DELETE）。 */
    public void delete(long userId, String provider) {
        secrets.findByUserIdAndProvider(userId, provider).ifPresent(entity -> {
            secrets.delete(entity);
            auditLogRepository.save(new AuditLog(userId, "SECRET_DELETE",
                    "{\"provider\":\"" + sanitize(provider) + "\"}"));
        });
    }

    @Override
    public Optional<String> plainValue(long userId, String providerKey) {
        return secrets.findByUserIdAndProvider(userId, providerKey)
                .map(entity -> crypto.decrypt(new SecretCrypto.Encrypted(
                        entity.getCiphertext(), entity.getIv(), entity.getAuthTag(),
                        entity.getKeyVersion())));
    }

    private static String sanitize(String provider) {
        return provider == null ? "" : provider.replaceAll("[^a-zA-Z0-9:._-]", "");
    }
}
