package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.RateLimitRule;
import com.cosine.stock.domain.market.RateLimitTierTable;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * tiers.yaml（vendored 副本：classpath tiers/tickflow-tiers.yaml）→ domain RateLimitTierTable。
 * YAML 解析归 infrastructure（票05 定的缝）；语义（rpm×batch/60s 滑窗）归 domain。
 */
public final class TickFlowTiers {

    public static final String RESOURCE = "tiers/tickflow-tiers.yaml";

    private TickFlowTiers() {
    }

    public static RateLimitTierTable loadDefault() {
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            return parse(in);
        } catch (Exception e) {
            throw new IllegalStateException("failed to load " + RESOURCE, e);
        }
    }

    @SuppressWarnings("unchecked")
    public static RateLimitTierTable parse(InputStream yaml) {
        Map<String, Object> raw = new Yaml().load(yaml);
        Map<String, Map<String, RateLimitRule>> tiers = new LinkedHashMap<>();
        raw.forEach((tier, capabilities) -> {
            Map<String, RateLimitRule> rules = new LinkedHashMap<>();
            ((Map<String, Object>) capabilities).forEach((capability, spec) -> {
                Map<String, Object> m = (Map<String, Object>) spec;
                Number rpm = (Number) m.get("rpm");
                Number batch = (Number) m.get("batch");
                if (rpm == null || batch == null) {
                    // 非限速能力（如 websocket.subscribe）——不入限速表
                    return;
                }
                rules.put(capability, new RateLimitRule(rpm.intValue(), batch.intValue()));
            });
            tiers.put(tier, rules);
        });
        return RateLimitTierTable.of(tiers);
    }

    /** 精简档位表（测试用）：单能力构造。 */
    public static RateLimitTierTable single(String tier, String capability, int rpm, int batch) {
        return RateLimitTierTable.of(Map.of(tier, Map.of(capability, new RateLimitRule(rpm, batch))));
    }
}
