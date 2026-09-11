package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.util.SafeEcho;

/**
 * 事件域错误码（架构巡检 C4 归一，2026-09-11）：此前同域三处散写——detail 入口
 * 裸串 "EVT-NF"、admin 裸串 "EVT-001"/"EVT-403"、analyze 入口借 agent 域
 * {@code AgentErrors.SESSION_NOT_FOUND} 表达「事件不存在」（跨域耦合 + 同语义
 * 两码两 HTTP 状态）；统一入注册表（ErrorHttpStatus：EVT-NF→404、EVT-403→403）。
 */
public final class EventErrors {

    /** 事件不存在（id 定位无行）→ 404。 */
    public static final String EVENT_NOT_FOUND = "EVT-NF";
    /** 入参 schema 不合法（title 长度/date 缺失/日期格式）→ 400 缺省。 */
    public static final String SCHEMA_INVALID = "EVT-001";
    /** 权限不足（非 ADMIN 录入）→ 403。 */
    public static final String FORBIDDEN = "EVT-403";
    /** 事件域 LLM 未配置/失败（400 缺省面——引导文案直达）。 */
    public static final String LLM_FAILED = "EVT-LLM";

    private EventErrors() {
    }

    public static BizException eventNotFound(String eventId) {
        return new BizException(EVENT_NOT_FOUND, "事件不存在: " + safe(eventId));
    }

    /** 日期解析（控制器入参 String→LocalDate；非法 → null 由调用方校验）。 */
    public static BizException schemaInvalid(String reason) {
        return new BizException(SCHEMA_INVALID, reason);
    }

    public static BizException forbidden() {
        return new BizException(FORBIDDEN, "仅 ADMIN 可录入事件");
    }

    public static BizException llmNotConfigured() {
        return new BizException(LLM_FAILED,
                "AI 未配置（AI_API_KEY/AI_BASE_URL/AI_MODEL_NAME），无法生成事件影响分析");
    }

    /** 错误回显净化（票03 口径——单点 SafeEcho.sanitize）。 */
    private static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
