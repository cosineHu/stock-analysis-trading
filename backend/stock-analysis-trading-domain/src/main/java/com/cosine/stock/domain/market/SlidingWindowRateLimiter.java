package com.cosine.stock.domain.market;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.Queue;

/**
 * 60 秒滑动窗口限流器（rpm 口径）。
 * 窗口内已消耗 rpm 次 → 拒绝；下一次可用时刻 = 最早一次消耗 + 60s。
 * 单能力实例非线程安全，由调用方（provider 客户端）按能力维度持有并同步。
 */
public final class SlidingWindowRateLimiter {

    private static final Duration WINDOW = Duration.ofSeconds(60);

    private final RateLimitRule rule;
    private final Queue<Instant> acquisitions = new ArrayDeque<>();

    public SlidingWindowRateLimiter(RateLimitRule rule) {
        this.rule = rule;
    }

    /** 尝试获取一次调用权；成功则记账。 */
    public synchronized boolean tryAcquire(Instant now) {
        evictExpired(now);
        if (acquisitions.size() >= rule.rpm()) {
            return false;
        }
        acquisitions.add(now);
        return true;
    }

    /** 窗口已满时的下一次可用时刻；未满返回 empty。 */
    public synchronized Optional<Instant> nextAvailableAt(Instant now) {
        evictExpired(now);
        if (acquisitions.size() < rule.rpm()) {
            return Optional.empty();
        }
        return Optional.of(acquisitions.peek().plus(WINDOW));
    }

    private void evictExpired(Instant now) {
        Instant cutoff = now.minus(WINDOW);
        // 半开窗口 [now-60s, now)：恰满 60 秒的占用已过期
        while (!acquisitions.isEmpty() && !acquisitions.peek().isAfter(cutoff)) {
            acquisitions.poll();
        }
    }
}
