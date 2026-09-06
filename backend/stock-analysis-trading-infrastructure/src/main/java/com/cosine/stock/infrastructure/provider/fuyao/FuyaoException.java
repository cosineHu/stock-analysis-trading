package com.cosine.stock.infrastructure.provider.fuyao;

import java.util.Optional;

/**
 * Fuyao 上游异常，携带业务错误码（docs/api/README.md 错误矩阵）：
 * 1xxx/2xxx = 调用方可修复（callerError=true，禁止重试）；
 * 4001/5xxx = 已在客户端内有界退避重试，重试耗尽后抛出；
 * 3002 = 不走异常（返回未就绪 Optional.empty）。
 */
public class FuyaoException extends RuntimeException {

    private final int upstreamCode;
    private final boolean callerError;
    private final String requestId;

    public FuyaoException(String message, int upstreamCode, boolean callerError, String requestId) {
        super(message);
        this.upstreamCode = upstreamCode;
        this.callerError = callerError;
        this.requestId = requestId;
    }

    /** 1xxx/2xxx/3001/3004：调用方错误，立即抛出、不重试。 */
    public static FuyaoException callerError(int code, String message, String requestId) {
        return new FuyaoException("fuyao caller error: code=" + code + ", message=" + message
                + ", request_id=" + requestId, code, true, requestId);
    }

    /** 4001/5xxx 重试耗尽 / HTTP 层故障。 */
    public static FuyaoException retryExhausted(int code, String message, String requestId, int attempts) {
        return new FuyaoException("fuyao retry exhausted after " + attempts
                + " attempts: code=" + code + ", message=" + message + ", request_id=" + requestId,
                code, false, requestId);
    }

    public int upstreamCode() {
        return upstreamCode;
    }

    public boolean isCallerError() {
        return callerError;
    }

    public Optional<String> requestId() {
        return Optional.ofNullable(requestId);
    }
}
