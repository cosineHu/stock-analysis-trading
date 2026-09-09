package com.cosine.stock.adapter.web.tsp;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 市场环境（regime）只读空形（票 M4.5 遗留顺路；TSP api/regime.py /latest 的
 * 空历史同形状）。本仓无 regime 数据面（ADR-0007：挖掘 require_regime=false
 * 恒定、regime_history 不建——worker 环境分组合法为空），此端点如实回
 * {@code {"row": null}}，消除 vendored 前端 MiningWorkbench 页对
 * {@code /api/regime/latest} 的 404 噪音（No static resource toast）。
 * 环境分组计算面（regime_history 落盘）归后续评估，不在本仓现状内。
 */
@RestController
@RequestMapping("/api/regime")
public class RegimeTspController {

    @GetMapping("/latest")
    public Map<String, Object> latest() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("row", null);
        return body;
    }
}
