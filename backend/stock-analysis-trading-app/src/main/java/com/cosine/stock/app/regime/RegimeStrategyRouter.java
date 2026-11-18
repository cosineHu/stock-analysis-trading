package com.cosine.stock.app.regime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.cosine.stock.app.strategy.StrategyLibrary;

import org.springframework.stereotype.Component;

/**
 * 周期→策略框架路由（M12-P1）：本仓情绪周期六阶段 × DSA 分析策略库
 * （{@code strategies/*.yaml} 15 套，{@link StrategyLibrary}）的 {@code
 * market_regimes} 行情标签接通——M11 之后「周期位置」与「分析框架」两条线
 * 各自存在但互不相识，这里给出确定性映射把前者路由到后者。
 *
 * <p><b>映射表为本仓设计</b>（两套词汇各自独立，非上游原生；DSA 原仓按行情
 * 标签路由策略的思想同源，具体六阶段↔五标签对照是本仓判断——
 * docs/m12-strategy-evidence-design.md §P1 偏差入册）：
 * <pre>
 *   rally(主升)  → trending_up    （趋势延续：多头排列/回踩低吸）
 *   climax(高潮) → volatile       （过热波动放大：风控优先框架）
 *   ignite(启动) → sector_hot     （「跟踪率先异动股」= 题材热度语义）
 *   ebb(退潮)    → trending_down  （下行趋势框架）
 *   ice(冰点)    → trending_down  （冰点是退潮极端形态，防守同族）
 *   repair(修复) → sideways       （修复期按箱体震荡对待）
 * </pre>
 * 红线：路由产物是<b>分析框架</b>（怎么看），不是标的清单（买什么）——
 * 不荐股纪律在路由层就成立。
 */
@Component
public class RegimeStrategyRouter {

    /** 六阶段 → DSA market_regimes 标签（未知 phase 不猜，返回 null）。 */
    static final Map<String, String> PHASE_TO_REGIME = Map.of(
            "rally", "trending_up",
            "climax", "volatile",
            "ignite", "sector_hot",
            "ebb", "trending_down",
            "ice", "trending_down",
            "repair", "sideways");

    private final StrategyLibrary library;

    public RegimeStrategyRouter(StrategyLibrary library) {
        this.library = library;
    }

    /** 阶段 → 行情标签（null/未知 phase → null——调用方如实空表，不猜）。 */
    public String regimeLabelFor(String phase) {
        return phase == null ? null : PHASE_TO_REGIME.get(phase);
    }

    /** 该阶段适配的策略框架全量资产（标签命中；空库/null/未知 phase → 空表）。 */
    public List<StrategyLibrary.StrategyAsset> suggest(String phase) {
        String label = phase == null ? null : PHASE_TO_REGIME.get(phase);
        if (label == null) {
            return List.of();
        }
        return library.all().stream()
                .filter(a -> a.marketRegimes().contains(label))
                .toList();
    }

    /**
     * 轻量行投影（无 instructions 大文本——latest 载荷/列表面用）：
     * name/display_name/description/category/aliases/market_regimes。
     */
    public List<Map<String, Object>> suggestRows(String phase) {
        return suggest(phase).stream().map(a -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", a.name());
            row.put("display_name", a.displayName());
            row.put("description", a.description());
            row.put("category", a.category());
            row.put("aliases", a.aliases());
            row.put("market_regimes", a.marketRegimes());
            return row;
        }).toList();
    }
}
