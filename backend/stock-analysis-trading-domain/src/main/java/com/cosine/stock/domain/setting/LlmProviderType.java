package com.cosine.stock.domain.setting;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.LlmErrors;

/**
 * LLM 供应商类型（票16）：schema fail-closed 校验 + 已知供应商默认根地址。
 *
 * <p>规则（不合法即拒，不静默修正）：
 * <ul>
 *   <li>所有类型必须给 model_name；</li>
 *   <li>openai_compatible / dashscope / ollama 必须显式给 base_url（无公认默认，
 *       臆造端点比报错更危险）；</li>
 *   <li>deepseek / kimi / glm / minimax 缺省时回填官方 OpenAI 兼容根地址；</li>
 *   <li>base_url 归一化：去除尾部 '/'（消费方统一拼 /chat/completions）。</li>
 * </ul>
 */
public enum LlmProviderType {

    OPENAI_COMPATIBLE(null, true),
    DASHSCOPE(null, true),
    DEEPSEEK("https://api.deepseek.com/v1", false),
    KIMI("https://api.moonshot.cn/v1", false),
    GLM("https://open.bigmodel.cn/api/paas/v4", false),
    MINIMAX("https://api.minimax.chat/v1", false),
    OLLAMA(null, true);

    private final String defaultBaseUrl;
    private final boolean requiresExplicitBaseUrl;

    LlmProviderType(String defaultBaseUrl, boolean requiresExplicitBaseUrl) {
        this.defaultBaseUrl = defaultBaseUrl;
        this.requiresExplicitBaseUrl = requiresExplicitBaseUrl;
    }

    /** 小写 slug（入库 provider_type 列；API 大小写不敏感）。 */
    public String code() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    public String defaultBaseUrl() {
        return defaultBaseUrl;
    }

    public boolean requiresExplicitBaseUrl() {
        return requiresExplicitBaseUrl;
    }

    /** 解析供应商类型：null/blank/未知 → LLM-001（非法类型被拒）。 */
    public static LlmProviderType from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw LlmErrors.providerInvalid(raw);
        }
        try {
            return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw LlmErrors.providerInvalid(raw);
        }
    }

    /**
     * schema 校验（fail-closed），返回归一化后的 base_url：
     * model_name 必填（所有类型）；要求显式 base_url 的类型缺失即拒；
     * 其余类型缺失回填 defaultBaseUrl。
     */
    public String validate(String modelName, String baseUrl) {
        if (modelName == null || modelName.isBlank()) {
            throw LlmErrors.schemaInvalid("model_name", "所有供应商类型 model_name 必填");
        }
        if (modelName.length() > 64) {
            throw LlmErrors.schemaInvalid("model_name", "model_name 超长（>64）");
        }
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        if (trimmed.isEmpty()) {
            if (requiresExplicitBaseUrl) {
                throw LlmErrors.schemaInvalid("base_url",
                        name().toLowerCase(java.util.Locale.ROOT) + " 必须显式提供 base_url");
            }
            return defaultBaseUrl;
        }
        if (trimmed.length() > 255) {
            throw LlmErrors.schemaInvalid("base_url", "base_url 超长（>255）");
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
