package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.market.executor.OverviewQryExe;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;

/**
 * TSP 市场总览端点（dashboard-settings-mirror 票02，ADR-0009 裸投影）。
 * 上游 GET /api/overview/market：看板单请求聚合；装配语义在 OverviewQryExe。
 */
@RestController
@RequestMapping("/api/overview")
public class OverviewTspController {

    private final OverviewQryExe overviewQryExe;

    public OverviewTspController(OverviewQryExe overviewQryExe) {
        this.overviewQryExe = overviewQryExe;
    }

    @GetMapping("/market")
    public Map<String, Object> market(
            @RequestParam(name = "as_of", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return overviewQryExe.marketOverview(asOf);
    }
}
