package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.market.executor.BoardFlowQryExe;
import com.cosine.stock.app.market.executor.OverviewQryExe;
import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TSP 市场总览端点（dashboard-settings-mirror 票02，ADR-0009 裸投影）。
 * 上游 GET /api/overview/market：看板单请求聚合；装配语义在 OverviewQryExe。
 * M72 /sector-flow：板块资金流排行（东财 clist f62——投资科学「资金流入」列
 * 吸收件，资金维度此前全仓缺失）。
 */
@RestController
@RequestMapping("/api/overview")
public class OverviewTspController {

    private final OverviewQryExe overviewQryExe;
    private final BoardFlowQryExe boardFlowQryExe;

    public OverviewTspController(OverviewQryExe overviewQryExe, BoardFlowQryExe boardFlowQryExe) {
        this.overviewQryExe = overviewQryExe;
        this.boardFlowQryExe = boardFlowQryExe;
    }

    @GetMapping("/market")
    public Map<String, Object> market(
            @RequestParam(name = "as_of", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return overviewQryExe.marketOverview(asOf);
    }

    /**
     * 板块资金流排行（东财 clist f62）：tag=industry|concept，limit 1..50。
     * 契约：{tag, available, rows:[{name, code, change_pct, main_net,
     * main_net_ratio}], source}——上游失败 available=false + rows 空（fail-closed
     * 如实降级，不造数 ADR-0003）。东财板块体系（BK 代码），与 THS 板块不同源。
     */
    @GetMapping("/sector-flow")
    public Map<String, Object> sectorFlow(
            @RequestParam(name = "tag", defaultValue = "industry") String tag,
            @RequestParam(name = "limit", defaultValue = "10") Integer limit) {
        int n = Math.max(1, Math.min(50, limit == null ? 10 : limit));
        Map<String, Object> body = new LinkedHashMap<>();
        String normalizedTag = "concept".equalsIgnoreCase(tag) ? "concept" : "industry";
        body.put("tag", normalizedTag);
        List<EastmoneyClient.BoardFlow> rows = boardFlowQryExe.rank(normalizedTag, n);
        if (rows == null) {
            body.put("available", false);
            body.put("rows", List.of());
            body.put("source", "unavailable");
            return body;
        }
        List<Map<String, Object>> projected = new java.util.ArrayList<>();
        for (EastmoneyClient.BoardFlow r : rows) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", r.name());
            row.put("code", r.code());
            row.put("change_pct", r.changePct());
            row.put("main_net", r.mainNet());
            row.put("main_net_ratio", r.mainNetRatio());
            projected.add(row);
        }
        body.put("available", true);
        body.put("rows", projected);
        body.put("source", "eastmoney:clist_f62");
        return body;
    }
}
