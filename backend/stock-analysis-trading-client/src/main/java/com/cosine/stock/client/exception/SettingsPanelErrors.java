package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.util.SafeEcho;

/**
 * 设置页新五页签（api-tokens / import / definitions / pages / about）parity 面
 * 错误码（与 {@link ReportErrors} 同风格）。
 *
 * <p>HTTP 映射（状态归属见 {@link ErrorHttpStatus} 注册表）：PANEL_DISABLED → 400
 * （缺省分支——无数据面的机制性写操作如实拒绝，{@code SETTINGS-AI-001} 同语义）；
 * PANEL_NOT_FOUND → <b>404</b>（空集页面按 id 定位不存在——诚实 404，
 * {@code REPORT_NOT_FOUND} 同映射面）。
 */
public final class SettingsPanelErrors {

    /** 机制面未建/本部署不开放（如实拒绝——语义 400，非 404 噪音）。 */
    public static final String PANEL_DISABLED = "PANEL-001";
    /** 空集存储按 id 定位不存在（诚实 404）。 */
    public static final String PANEL_NOT_FOUND = "PANEL-NF";

    private SettingsPanelErrors() {
    }

    /** 空集页面 id 定位不存在（路径定位诚实 404）。 */
    public static BizException panelNotFound(String what, String id) {
        return new BizException(PANEL_NOT_FOUND, what + "不存在: " + safe(id));
    }

    /** 机制面未建如实拒绝（语义 400）。 */
    public static BizException panelDisabled(String message) {
        return new BizException(PANEL_DISABLED, message);
    }

    /** 错误消息回显净化（单点 {@link SafeEcho#sanitize}）。 */
    public static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
