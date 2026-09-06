package com.cosine.stock.domain.market;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 限速档位表：tier → capability → {@link RateLimitRule}（rpm×batch）。
 * 语义源自 TSP tiers.yaml；YAML 文件解析属 infrastructure，
 * domain 只承载结构化档位定义与查找（fail-closed）。
 */
public final class RateLimitTierTable {

    private final Map<String, Map<String, RateLimitRule>> tiers;

    private RateLimitTierTable(Map<String, Map<String, RateLimitRule>> tiers) {
        this.tiers = tiers;
    }

    public static RateLimitTierTable of(Map<String, Map<String, RateLimitRule>> tiers) {
        Map<String, Map<String, RateLimitRule>> copy = new LinkedHashMap<>();
        tiers.forEach((tier, capabilities) -> copy.put(tier, new LinkedHashMap<>(capabilities)));
        return new RateLimitTierTable(copy);
    }

    public Set<String> tiers() {
        return tiers.keySet();
    }

    /** 某档位登记的全部限速能力名（票18 probe 能力清单用）；未知档位返回空集。 */
    public Set<String> capabilities(String tier) {
        Map<String, RateLimitRule> capabilities = tiers.get(tier);
        return capabilities == null ? Set.of() : Set.copyOf(capabilities.keySet());
    }

    /** fail-closed 查找：档位或能力缺失即抛错，不静默回退默认限速。 */
    public RateLimitRule require(String tier, String capability) {
        return tryResolve(tier, capability)
                .orElseThrow(() -> new IllegalArgumentException(
                        "no rate limit rule for tier=" + tier + ", capability=" + capability));
    }

    public Optional<RateLimitRule> tryResolve(String tier, String capability) {
        Map<String, RateLimitRule> capabilities = tiers.get(tier);
        if (capabilities == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(capabilities.get(capability));
    }
}
