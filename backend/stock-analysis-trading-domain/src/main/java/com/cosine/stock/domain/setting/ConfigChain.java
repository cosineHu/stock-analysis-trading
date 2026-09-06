package com.cosine.stock.domain.setting;

import java.util.Optional;

/**
 * 配置生效优先级链（§9.3）：
 * 注册表默认（部署期默认）→ SYSTEM 全局值 → 用户覆盖 → 用户密钥（最高）。
 * 高层为 null/blank 时回退下一层；用户密钥仅对密钥类配置参与（由调用方作为 userSecret 传入）。
 */
public final class ConfigChain {

    private ConfigChain() {
    }

    public static Optional<String> resolve(String registryDefault,
                                           String systemValue,
                                           String userValue,
                                           String userSecret) {
        return firstPresent(userSecret, userValue, systemValue, registryDefault);
    }

    private static Optional<String> firstPresent(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
