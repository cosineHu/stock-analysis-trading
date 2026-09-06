package com.cosine.stock.domain.market;

import java.time.Duration;

/**
 * 限速档位规则（rpm × batch，语义源自 TSP tiers.yaml）。
 * rpm = 每分钟调用次数上限；batch = 单次调用最大标的数。
 */
public record RateLimitRule(int rpm, int batch) {

    public RateLimitRule {
        if (rpm <= 0 || batch <= 0) {
            throw new IllegalArgumentException("rpm and batch must be positive: rpm=" + rpm + ", batch=" + batch);
        }
    }

    /** 平均最小调用间隔（rpm 次/分钟 → 60/rpm 秒）。 */
    public Duration minInterval() {
        return Duration.ofSeconds(60L / rpm);
    }
}
