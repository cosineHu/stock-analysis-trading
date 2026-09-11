package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * 知识库域错误码（§10.9 雏形）：参数校验 400 缺省（注册表免登记）；
 * 报告不存在复用 {@code ReportErrors.REPORT_NOT_FOUND}（已登记 404）。
 */
public final class KnowledgeErrors {

    public static final String SCHEMA_INVALID = "KNOW-001";
    /** 权限不足（非 ADMIN 写结论）→ 403。 */
    public static final String FORBIDDEN = "KNOW-403";

    private KnowledgeErrors() {
    }

    public static BizException schemaInvalid(String reason) {
        return new BizException(SCHEMA_INVALID, reason);
    }
}
