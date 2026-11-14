package com.cosine.stock.domain.market;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 限速档位与滑动窗口限流（rpm×batch 口径，语义源自 TSP tiers.yaml）。
 */
class RateLimitTest {

    @Test
    void ruleCarriesRpmAndBatch() {
        RateLimitRule rule = new RateLimitRule(60, 100);
        assertThat(rule.rpm()).isEqualTo(60);
        assertThat(rule.batch()).isEqualTo(100);
        // 每分钟 60 次 → 平均间隔 1 秒
        assertThat(rule.minInterval()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void slidingWindowRejectsBeyondRpmAndComputesNextAvailable() {
        Instant t0 = Instant.parse("2026-09-04T02:00:00Z");
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(new RateLimitRule(3, 5));

        assertThat(limiter.tryAcquire(t0)).isTrue();
        assertThat(limiter.tryAcquire(t0.plusSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(t0.plusSeconds(20))).isTrue();
        // 窗口内第 4 次：拒绝
        assertThat(limiter.tryAcquire(t0.plusSeconds(30))).isFalse();
        // 下一次可用 = 最早一次 + 60s
        assertThat(limiter.nextAvailableAt(t0.plusSeconds(30)))
                .isEqualTo(Optional.of(t0.plusSeconds(60)));
        // 过期后恢复
        assertThat(limiter.tryAcquire(t0.plusSeconds(60))).isTrue();
    }

    @Test
    void windowSlidesWithinRpm() {
        Instant t0 = Instant.parse("2026-09-04T02:00:00Z");
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(new RateLimitRule(2, 1));

        assertThat(limiter.tryAcquire(t0)).isTrue();
        assertThat(limiter.tryAcquire(t0.plusSeconds(30))).isTrue();
        assertThat(limiter.tryAcquire(t0.plusSeconds(45))).isFalse();
        // t0 的占用滑出窗口
        assertThat(limiter.tryAcquire(t0.plusSeconds(61))).isTrue();
    }

    @Test
    void emptyLimiterHasNoWait() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(new RateLimitRule(60, 100));
        assertThat(limiter.nextAvailableAt(Instant.now())).isEmpty();
    }

    @Test
    void tierTableResolvesRulesPerTierAndCapability() {
        // 节选自 TSP tiers.yaml（none/free/starter）
        RateLimitTierTable table = RateLimitTierTable.of(Map.of(
                "none", Map.of(
                        "kline.daily.by_symbol", new RateLimitRule(60, 1),
                        "kline.daily.batch", new RateLimitRule(60, 100)),
                "free", Map.of(
                        "quote.by_symbol", new RateLimitRule(10, 5),
                        "kline.daily.by_symbol", new RateLimitRule(60, 1),
                        "kline.daily.batch", new RateLimitRule(60, 100)),
                "starter", Map.of(
                        "quote.by_symbol", new RateLimitRule(60, 50),
                        "quote.batch", new RateLimitRule(60, 50))));

        assertThat(table.tiers()).containsExactlyInAnyOrder("none", "free", "starter");
        // 同能力不同档位：free 10次/分·批5 vs starter 60次/分·批50
        assertThat(table.require("free", "quote.by_symbol")).isEqualTo(new RateLimitRule(10, 5));
        assertThat(table.require("starter", "quote.by_symbol")).isEqualTo(new RateLimitRule(60, 50));
        assertThat(table.require("none", "kline.daily.batch")).isEqualTo(new RateLimitRule(60, 100));
        // 档位独有能力
        assertThat(table.tryResolve("none", "quote.by_symbol")).isEmpty();
    }

    @Test
    void tierTableFailsClosedOnUnknownEntries() {
        RateLimitTierTable table = RateLimitTierTable.of(Map.of(
                "free", Map.of("quote.by_symbol", new RateLimitRule(10, 5))));

        assertThat(table.tryResolve("unknown-tier", "quote.by_symbol")).isEmpty();
        assertThat(table.tryResolve("free", "unknown.capability")).isEmpty();
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> table.require("free", "unknown.capability"));
    }
}
