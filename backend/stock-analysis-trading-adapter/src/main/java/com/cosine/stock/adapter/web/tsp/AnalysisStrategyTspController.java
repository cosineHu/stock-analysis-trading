package com.cosine.stock.adapter.web.tsp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.strategy.StrategyLibrary;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * DSA 分析策略框架 API 面（M12-P1 票）：{@code strategies/*.yaml} 15 套
 * 分析框架（StrategyLibrary，daily_stock_analysis 原文移植）的只读 REST 面。
 *
 * <p>与 {@code /api/strategies}（交易策略目录，asset_type 路由的 python
 * 策略资产）是<b>两个域</b>：这里是「怎么看」的分析框架（instructions 全文
 * + market_regimes 行情适配标签），供环境页「当前阶段适配框架」区块与助手
 * 工具消费；不产生标的清单（不荐股红线）。轻量列表（无 instructions 大文本）
 * 与详情（含全文）分开——列表面 15 套全量只回元数据。
 */
@RestController
@RequestMapping("/api/analysis-strategies")
public class AnalysisStrategyTspController {

    private final StrategyLibrary library;

    public AnalysisStrategyTspController(StrategyLibrary library) {
        this.library = library;
    }

    /** GET 列表：15 套轻量行（可选 regime 行情标签过滤，如 trending_up）。 */
    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String regime) {
        List<Map<String, Object>> rows = library.all().stream()
                .filter(a -> regime == null || regime.isBlank()
                        || a.marketRegimes().contains(regime))
                .map(AnalysisStrategyTspController::lightRow)
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategies", rows);
        out.put("total", rows.size());
        return out;
    }

    /** GET 详情：单套框架全文（instructions 原文；未知 name/别名 → 400）。 */
    @GetMapping("/{name}")
    public Map<String, Object> detail(@PathVariable String name) {
        StrategyLibrary.StrategyAsset asset = library.byNameOrAlias(name)
                .orElseThrow(() -> new BizException("ANALYSIS-STRATEGY-404",
                        "未知分析策略框架: " + name));
        Map<String, Object> out = lightRow(asset);
        out.put("core_rules", asset.coreRules());
        out.put("instructions", asset.instructions());
        return out;
    }

    /** 轻量行投影（与 RegimeStrategyRouter.suggestRows 同键集）。 */
    private static Map<String, Object> lightRow(StrategyLibrary.StrategyAsset a) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", a.name());
        row.put("display_name", a.displayName());
        row.put("description", a.description());
        row.put("category", a.category());
        row.put("aliases", a.aliases());
        row.put("market_regimes", a.marketRegimes());
        return row;
    }
}
