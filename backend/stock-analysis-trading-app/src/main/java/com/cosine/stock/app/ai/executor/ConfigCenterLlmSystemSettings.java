package com.cosine.stock.app.ai.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * {@link LlmSystemSettings} 的配置中心实现（票09 SettingResolveQryExe 适配）。
 * 解析链（注册表默认 → SYSTEM 覆盖 → 用户覆盖）上全空时 resolve 抛 CFG-003，
 * 本层把「无值」归一为 empty，让生效链第 3 层自然落空。
 */
@Component
public class ConfigCenterLlmSystemSettings implements LlmSystemSettings {

    private final SettingResolveQryExe settingResolveQryExe;

    public ConfigCenterLlmSystemSettings(SettingResolveQryExe settingResolveQryExe) {
        this.settingResolveQryExe = settingResolveQryExe;
    }

    @Override
    public Optional<String> stringValue(String configKey) {
        try {
            String value = settingResolveQryExe.resolve(UserConfigValueRepository.SYSTEM_USER_ID, configKey).value();
            return (value == null || value.isBlank()) ? Optional.empty() : Optional.of(value.trim());
        } catch (BizException e) {
            return Optional.empty();
        }
    }
}
