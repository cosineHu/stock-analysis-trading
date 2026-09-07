package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.data.executor.DataStatusQryExe;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * TSP 兼容数据面状态端点（票 M2-09 点亮补缺，ADR-0006 原生 JSON）。
 * GET /api/data/status（api-contract §2.11 DataStatus）：Screener 页 as_of 的
 * 唯一来源（enriched.latest_date/earliest_date 驱动日期器与自动运行链）。
 * 聚合语义见 {@link DataStatusQryExe}（enriched 真实统计，其余表位 null）。
 */
@RestController
public class DataTspController {

    private final DataStatusQryExe statusQryExe;

    public DataTspController(DataStatusQryExe statusQryExe) {
        this.statusQryExe = statusQryExe;
    }

    /** GET /api/data/status：数据面各表统计（M2 仅 enriched 真实）。 */
    @GetMapping("/api/data/status")
    public Map<String, Object> status() {
        return statusQryExe.status();
    }
}
