package com.cosine.stock.app.strategy;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

/**
 * 自然语言策略资产库（吸收矩阵 2026-09-13，DSA strategies/*.yaml 原文移植）：
 * 15 套社区验证的分析策略（多头趋势/缩量回踩/缠论/波浪/龙头/情绪周期/事件驱动/
 * 预期差/成长质量/题材热度/一阳三阴…），每套 = instructions 分析框架 +
 * market_regimes 行情适配标签 + core_rules 七条交易理念编号引用。
 *
 * <p>来源：daily_stock_analysis pinned 303f4e1c18b7 strategies/ 目录逐字拷贝
 * （仅注释头不动），启动期 classpath 一次性装载（boot jar 内
 * {@code strategies/*.yaml}，PathMatchingResourcePatternResolver 覆盖 jar 内）。
 * 消费方：研究 Agent 工具（list_strategies / get_strategy_detail，M6 工具面）——
 * Agent 按行情标签（trending_up/sideways/volatile…）路由策略后取 instructions
 * 注入分析上下文。YAML 是产品资产：公式进代码、方法论进 YAML（VT skills 分离原则）。
 */
@Component
public class StrategyLibrary {

    private static final Logger log = LoggerFactory.getLogger(StrategyLibrary.class);

    /** 单策略资产（YAML 键 → 原名投影；instructions 全文保留中文原文）。 */
    public record StrategyAsset(String name, String displayName, String description,
                                String category, List<Integer> coreRules,
                                List<String> marketRegimes, List<String> aliases,
                                String instructions) {
    }

    private final List<StrategyAsset> assets;

    public StrategyLibrary() {
        this.assets = load();
        log.info("strategy library loaded: {} assets from classpath:strategies/*.yaml", assets.size());
    }

    public List<StrategyAsset> all() {
        return assets;
    }

    /** 按策略名或别名（中文别名含「趋势」「龙头」等）精确匹配。 */
    public Optional<StrategyAsset> byNameOrAlias(String key) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        String needle = key.trim().toLowerCase(Locale.ROOT);
        return assets.stream()
                .filter(a -> a.name().equalsIgnoreCase(needle)
                        || a.aliases().stream().anyMatch(x -> x.equalsIgnoreCase(needle)))
                .findFirst();
    }

    @SuppressWarnings("unchecked")
    private static List<StrategyAsset> load() {
        try {
            Resource[] files = new PathMatchingResourcePatternResolver()
                    .getResources("classpath*:strategies/*.yaml");
            Yaml yaml = new Yaml();
            return Arrays.stream(files)
                    .map(r -> {
                        try (var in = r.getInputStream()) {
                            return (Map<String, Object>) yaml.load(in);
                        } catch (Exception e) {
                            throw new IllegalStateException("strategy yaml read failed: " + r, e);
                        }
                    })
                    .map(StrategyLibrary::toAsset)
                    .sorted(Comparator.comparing(StrategyAsset::name))
                    .toList();
        } catch (Exception e) {
            log.warn("strategy library load failed (空库降级，不影响会话): {}", e.toString());
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static StrategyAsset toAsset(Map<String, Object> y) {
        return new StrategyAsset(
                str(y.get("name")),
                str(y.get("display_name")),
                str(y.get("description")),
                str(y.get("category")),
                ((List<Number>) y.getOrDefault("core_rules", List.of())).stream()
                        .map(Number::intValue).toList(),
                ((List<String>) y.getOrDefault("market_regimes", List.of())),
                ((List<String>) y.getOrDefault("aliases", List.of())),
                str(y.get("instructions")));
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
