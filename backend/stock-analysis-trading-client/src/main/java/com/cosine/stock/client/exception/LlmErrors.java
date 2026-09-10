package com.cosine.stock.client.exception;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;

/**
 * LLM 配置域错误码（票16；与 AuthErrors 同风格的 ErrorCode 雏形）。
 */
public final class LlmErrors {

    public static final String PROVIDER_INVALID = "LLM-001";
    public static final String SCHEMA_INVALID = "LLM-002";
    public static final String CONFIG_NOT_FOUND = "LLM-003";
    public static final String NAME_TAKEN = "LLM-004";
    public static final String PURPOSE_INVALID = "LLM-005";
    public static final String NO_MODEL_RESOLVED = "LLM-006";

    private LlmErrors() {
    }

    public static BizException providerInvalid(String raw) {
        return new BizException(PROVIDER_INVALID, "不支持的 LLM 供应商类型: " + safe(raw));
    }

    public static BizException schemaInvalid(String field, String reason) {
        return new BizException(SCHEMA_INVALID, "LLM 配置字段不合法 [" + field + "]: " + reason);
    }

    public static BizException configNotFound(long configId) {
        return new BizException(CONFIG_NOT_FOUND, "LLM 配置不存在: " + configId);
    }

    public static BizException nameTaken(String name) {
        return new BizException(NAME_TAKEN, "LLM 配置名已存在: " + safe(name));
    }

    public static BizException purposeInvalid(String raw) {
        return new BizException(PURPOSE_INVALID, "不支持的 LLM 用途: " + safe(raw)
                + "（可用 " + "EXPERT_ANALYSIS/RESEARCH_AGENT/REPORT/DEFAULT）");
    }

    /** 引导错误（生效链第 4 层落空时由调用方抛出）。 */
    public static BizException noModelResolved() {
        return new BizException(NO_MODEL_RESOLVED,
                "未找到可用的 LLM 配置：请在设置中心添加模型配置（或由管理员配置 SYSTEM 公共模型）");
    }

    /** 错误回显净化（票03 口径；架构评审候选 1 归一——单点 SafeEcho.sanitize）。 */
    private static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
