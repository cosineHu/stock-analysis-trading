package com.cosine.stock.client.exception;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;

/**
 * AI 日报报告域错误码（票 M5-03；与 {@link MiningErrors} 同风格）。
 *
 * <p>HTTP 映射（状态归属见 {@link ErrorHttpStatus} 注册表）：PARAM_INVALID → 400（缺省分支）；
 * REPORT_NOT_FOUND → <b>404</b>（路径定位报告不存在；M78 起 AI 报告存档按 owner 隔离，
 * 删除他人条目与不存在同落此码——不泄漏他人条目存在性，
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
    /** 错误回显净化（票03 口径；架构评审候选 1 归一——单点 SafeEcho.sanitize）。 */
    public static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
