package com.cosine.stock.infrastructure.provider.tickflow;

import java.time.Instant;
import java.util.Optional;

/**
 * TickFlow 上游异常。rateLimited=true 表示本地限速拒绝（未打上游），
 * retryAt 携带滑动窗口的下一次可用时刻（退避提示）。
 */
public class TickFlowException extends RuntimeException {

    private final boolean rateLimited;
    private final Instant retryAt;
    private final Integer upstreamStatus;

    public TickFlowException(String message, boolean rateLimited, Instant retryAt, Integer upstreamStatus) {
        super(message);
        this.rateLimited = rateLimited;
        this.retryAt = retryAt;
        this.upstreamStatus = upstreamStatus;
    }

    public static TickFlowException rateLimited(Instant retryAt, String tier, String capability) {
        return new TickFlowException(
                "rate limited (tier=" + tier + ", capability=" + capability + "), retryAt=" + retryAt,
                true, retryAt, null);
    }

    public static TickFlowException upstream(int status, String body) {
        return new TickFlowException("tickflow upstream error: status=" + status + ", body=" + body,
                false, null, status);
    }

    public boolean isRateLimited() {
        return rateLimited;
    }

    public Optional<Instant> retryAt() {
        return Optional.ofNullable(retryAt);
    }

    public Optional<Integer> upstreamStatus() {
        return Optional.ofNullable(upstreamStatus);
    }
}
