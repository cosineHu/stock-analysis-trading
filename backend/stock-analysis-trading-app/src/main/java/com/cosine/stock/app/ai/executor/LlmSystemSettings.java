package com.cosine.stock.app.ai.executor;

import java.util.Optional;

/**
 * SYSTEM 公共模型设置端口（票16 生效链第 3 层）：
 * 从配置中心解析 'llm.system.base-url' / 'llm.system.model-name' 等键。
 * 实现见 {@link ConfigCenterLlmSystemSettings}（SettingResolveQryExe 适配）。
 */
public interface LlmSystemSettings {

    /** 无任何可用值（链上全空）时回 empty，不抛引导错误。 */
    Optional<String> stringValue(String configKey);
}
