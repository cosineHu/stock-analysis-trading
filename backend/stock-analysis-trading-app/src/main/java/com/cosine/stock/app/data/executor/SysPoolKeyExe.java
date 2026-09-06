package com.cosine.stock.app.data.executor;

import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.datasource.SysDataSourcePoolStore;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * SYSTEM 凭证池取 key 实现（票18）：取 provider 内最新 enabled 条目，
 * 在调用瞬间解密（与 UserSecretCmdExe 同语义 —— 解密不落缓存、不回明文给 API）。
 */
@Component
public class SysPoolKeyExe implements SystemDataSourceKeys {

    private final SysDataSourcePoolStore pool;
    private final SecretCrypto crypto;

    public SysPoolKeyExe(SysDataSourcePoolStore pool, SecretCrypto crypto) {
        this.pool = pool;
        this.crypto = crypto;
    }

    @Override
    public Optional<String> plainValue(String provider) {
        return pool.latestEnabled(provider).map(entry -> crypto.decrypt(
                new SecretCrypto.Encrypted(entry.ciphertext(), entry.iv(),
                        entry.authTag(), entry.keyVersion())));
    }
}
