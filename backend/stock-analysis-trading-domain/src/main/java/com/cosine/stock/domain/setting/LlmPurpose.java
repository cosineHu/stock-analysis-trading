package com.cosine.stock.domain.setting;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.LlmErrors;

import java.util.Locale;

/**
 * LLM 配置用途（票16）：按用途分流调用，生效链 = 用户 purpose 级 → 用户默认 → SYSTEM 公共模型 → 引导配置。
 */
public enum LlmPurpose {

    EXPERT_ANALYSIS,
    RESEARCH_AGENT,
    REPORT,
    DEFAULT;

    /** 解析用途：null/blank/未知 → LLM-005。 */
    public static LlmPurpose from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw LlmErrors.purposeInvalid(raw);
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw LlmErrors.purposeInvalid(raw);
        }
    }
}
