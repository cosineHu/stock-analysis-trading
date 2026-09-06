package com.cosine.stock.domain.data;

import com.cosine.stock.client.exception.DataSourceErrors;

import java.util.Locale;
import java.util.Set;
/**
 * 金融数据源类型（票18）：schema fail-closed 校验 + 档位（tier）合法性。
 *
 * <p>档位模型（不合法即拒，不静默修正）：
 * <ul>
 *   <li>TICKFLOW：五档 none/free/starter/pro/expert —— 与 vendored
 *       tiers/tickflow-tiers.yaml（TSP tiers.yaml 副本）逐字对应；none = 无 key/free-api 通道；</li>
 *   <li>FUYAO：无档位概念（docs/api 契约未定义套餐分层）→ 固定 'standard'，
 *       缺省回填、他值拒绝（不臆造上游不存在的分层）。</li>
 * </ul>
 */
public enum DataSourceType {

    TICKFLOW(Set.of("none", "free", "starter", "pro", "expert")),
    FUYAO(Set.of("standard"));

    private final Set<String> validTiers;

    DataSourceType(Set<String> validTiers) {
        this.validTiers = validTiers;
    }

    /** 小写 slug（入库 provider 列；API 大小写不敏感）。 */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    public Set<String> validTiers() {
        return validTiers;
    }

    public boolean hasTierConcept() {
        return this != FUYAO;
    }

    /** 解析数据源类型：null/blank/未知 → DS-001（非法类型被拒）。 */
    public static DataSourceType from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw DataSourceErrors.providerInvalid(raw);
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw DataSourceErrors.providerInvalid(raw);
        }
    }

    /**
     * 档位校验（fail-closed），返回归一化后的 tier：
     * FUYAO 缺省回填 'standard'，显式他值拒；TICKFLOW 必须落在五档白名单内。
     */
    public String validateTier(String tier) {
        String trimmed = tier == null ? "" : tier.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            if (hasTierConcept()) {
                throw DataSourceErrors.schemaInvalid("tier",
                        code() + " 必须显式提供 tier " + validTiers);
            }
            return validTiers.iterator().next();
        }
        if (!validTiers.contains(trimmed)) {
            throw DataSourceErrors.schemaInvalid("tier",
                    code() + " 不支持档位 '" + sanitized(trimmed) + "'（可用 " + validTiers + "）");
        }
        return trimmed;
    }

    private static String sanitized(String raw) {
        return raw.replaceAll("[^a-zA-Z0-9._-]", "");
    }

    /** user_secrets provider 约定（票09 体系复用）：datasource:{id}。 */
    public static String secretProviderKey(long dataSourceId) {
        return "datasource:" + dataSourceId;
    }
}
