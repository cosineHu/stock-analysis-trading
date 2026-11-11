package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * AI 助手域错误码（AssistantTspController）。
 *
 * <p>{@link #ACTION_NOT_FOUND} 必须映射 404：前端 {@code store.ts} 在 decision 端点
 * 返回非 2xx 时把确认卡置为 denied（本地降级），返 200 会让卡片一直挂在「等待确认」。
 */
public final class AssistantErrors {

    /** 决策请求不存在或已过期（120 秒未确认即回收）。 */
    public static final String ACTION_NOT_FOUND = "ASSISTANT-ACTION-404";
    /** 每用户并发对话流超限。 */
    public static final String QUOTA_EXCEEDED = "ASSISTANT-QUOTA-001";

    private AssistantErrors() {
    }

    /** 决策目标不存在/已过期（不区分两态——前端处理相同，也不泄露内部注册表状态）。 */
    public static BizException actionNotFound() {
        return new BizException(ACTION_NOT_FOUND, "确认请求不存在或已过期");
    }
}
