package com.cosine.stock.app.setting.executor;

import java.util.Optional;

/**
 * 用户密钥的内存态读取（领域端口；实现见 UserSecretCmdExe——解密仅发生在调用瞬间）。
 */
public interface UserSecretProvider {

    /** 明文值（仅在调用 provider 的瞬间使用，禁止缓存/输出）。 */
    Optional<String> plainValue(long userId, String providerKey);
}
