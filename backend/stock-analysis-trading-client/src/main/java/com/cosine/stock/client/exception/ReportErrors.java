package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * AI 日报报告域错误码（票 M5-03；与 {@link MiningErrors} 同风格）。
 *
 * <p>HTTP 映射（GlobalExceptionHandler）：PARAM_INVALID → 400（缺省分支）；
 * REPORT_NOT_FOUND → <b>404</b>（路径定位报告不存在——系统级产物无用户隔离维度，
 * 不存在即 404，{@code MiningErrors.RUN_NOT_FOUND} 同映射面）。
 */
public final class ReportErrors {

    /** 报告参数非法（时段未知、分页越界等 fail-closed 面）。 */
    public static final String PARAM_INVALID = "REPORT-001";
    /** 报告不存在（路径定位 id 无行——404）。 */
    public static final String REPORT_NOT_FOUND = "REPORT-NF";

    private ReportErrors() {
    }

    public static BizException reportNotFound(String id) {
        return new BizException(REPORT_NOT_FOUND, "报告不存在: " + safe(id));
    }

    /**
     * 错误消息回显净化（MiningRunExe.safe 同款）：白名单字符过滤 + 64 字符截断——
     * 防注入/防泄露/防超长放大（工单 safe() 沿袭要求）。
     */
    public static String safe(String raw) {
        if (raw == null) {
            return "null";
        }
        String filtered = raw.replaceAll("[^a-zA-Z0-9._\\-]", "");
        return filtered.length() <= 64 ? filtered : filtered.substring(0, 64);
    }
}
