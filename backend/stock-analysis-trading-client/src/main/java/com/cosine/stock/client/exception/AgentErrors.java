package com.cosine.stock.client.exception;

/**
 * 研究 Agent 会话域错误码（票 M6-04；与 {@link MiningErrors} 同风格）。
 *
 * <p>HTTP 映射（状态归属见 {@link ErrorHttpStatus} 注册表）：PARAM/STATE/LLM 类
 * → 400（缺省分支）；SESSION_NOT_FOUND → <b>404</b>（授权谓词：跨用户/不存在
 * 会话同 404 不泄露存在性，mining run 隔离谓词同款）。
 */
public final class AgentErrors {

    /** 会话请求参数非法（message 空超长、title 超长等）。 */
    public static final String PARAM_INVALID = "AGENT-001";
    /** 会话不存在或非当前用户（隔离谓词——跨用户同 404，不泄露存在性）。 */
    public static final String SESSION_NOT_FOUND = "AGENT-NF";
    /** 会话状态非法：对已有活跃轮次的会话重复发起等状态机违规。 */
    public static final String SESSION_STATE_INVALID = "AGENT-STATE";
    /** Agent 编排失败：LLM 调用失败/流中断未产出最终答案（detail 随 safe() 摘要）。 */
    public static final String ORCHESTRATION_FAILED = "AGENT-LLM";

    private AgentErrors() {
    }
}
