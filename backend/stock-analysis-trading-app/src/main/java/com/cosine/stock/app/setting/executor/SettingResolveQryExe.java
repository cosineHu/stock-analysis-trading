package com.cosine.stock.app.setting.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.setting.ConfigChain;
import com.cosine.stock.domain.setting.ConfigValueType;
import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.setting.ConfigDefinitionEntity;
import com.cosine.stock.infrastructure.storage.setting.ConfigDefinitionRepository;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;

import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 配置解析（票09）：优先级链 = 注册表默认 → SYSTEM(0 号用户) → 用户覆盖 → 用户密钥。
 * 密钥类配置（category = secret）从 user_secrets 解密值参与最高层；
 * 但 HTTP 响应只回掩码（§9.4：明文仅在调用 provider 的瞬间于内存出现），
 * 明文消费走 {@link UserSecretProvider}（进程内）。
 */
@Component
public class SettingResolveQryExe {

    private final ConfigDefinitionRepository definitions;
    private final UserConfigValueRepository userValues;
    private final UserSecretProvider secretProvider;

    public SettingResolveQryExe(ConfigDefinitionRepository definitions,
                                UserConfigValueRepository userValues,
                                UserSecretProvider secretProvider) {
        this.definitions = definitions;
        this.userValues = userValues;
        this.secretProvider = secretProvider;
    }

    public record Resolved(String value, String source) {
    }

    public Resolved resolve(long userId, String configKey) {
        ConfigDefinitionEntity def = definitions.findById(configKey)
                .orElseThrow(() -> new BizException("CFG-001", "未注册的配置项: " + configKey));
        boolean isSecret = "secret".equals(def.getCategory());

        // 用户密钥层（仅密钥类配置参与；约定 config_key = "secret." + provider）
        String userSecret = null;
        if (isSecret) {
            String provider = configKey.startsWith("secret.")
                    ? configKey.substring("secret.".length()) : configKey;
            userSecret = secretProvider.plainValue(userId, provider).orElse(null);
        }
        String systemValue = userValues.findValue(UserConfigValueRepository.SYSTEM_USER_ID, configKey).orElse(null);
        String userValue = userValues.findValue(userId, configKey).orElse(null);

        String value = ConfigChain.resolve(def.getDefaultValue(), systemValue, userValue, userSecret)
                .orElseThrow(() -> new BizException("CFG-003", "配置项无任何可用值: " + configKey));

        // 密钥类配置：HTTP 只回掩码（§9.4），明文仅供进程内 provider 消费
        if (isSecret) {
            String source = (userSecret != null) ? "user_secret"
                    : (userValue != null && !userValue.isBlank()) ? "user"
                    : (systemValue != null && !systemValue.isBlank()) ? "system" : "registry_default";
            return new Resolved(SecretCrypto.mask(value), source);
        }

        String source = firstSource(userSecret, userValue, systemValue, def.getDefaultValue());
        return new Resolved(ConfigValueType.valueOf(def.getValueType()).validate(value), source);
    }

    /** 用户覆盖写入（fail-closed 校验后落库）。 */
    public void setUserValue(long userId, String configKey, String rawValue) {
        ConfigDefinitionEntity def = definitions.findById(configKey)
                .orElseThrow(() -> new BizException("CFG-001", "未注册的配置项: " + configKey));
        if ("READONLY".equals(def.getScope())) {
            throw new BizException("CFG-004", "只读配置项不可覆盖: " + configKey);
        }
        String validated = ConfigValueType.valueOf(def.getValueType()).validate(rawValue);
        userValues.upsert(userId, configKey, validated);
    }

    public void deleteUserValue(long userId, String configKey) {
        userValues.delete(userId, configKey);
    }

    private static String firstSource(String... layers) {
        String[] names = {"user_secret", "user", "system", "registry_default"};
        for (int i = 0; i < layers.length; i++) {
            if (layers[i] != null && !layers[i].isBlank()) {
                return names[i];
            }
        }
        return "none";
    }
}
