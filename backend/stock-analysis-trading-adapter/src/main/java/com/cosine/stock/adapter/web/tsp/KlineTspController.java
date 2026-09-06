package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.kline.executor.KlineDailyQryExe;
import com.cosine.stock.domain.market.KlineRow;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TSP 兼容 K线端点（ADR-0006 双风格：本包返回原生 JSON，不走 COLA Response 包装）。
 * GET /api/kline/daily?symbol=&days= | &start_date=&end_date
 * 响应形状见 docs/api-contract.md §2.3；symbol 出入参均为 thscode。
 */
@RestController
@RequestMapping("/api/kline")
public class KlineTspController {

    private final KlineDailyQryExe klineDailyQryExe;

    public KlineTspController(KlineDailyQryExe klineDailyQryExe) {
        this.klineDailyQryExe = klineDailyQryExe;
    }

    @GetMapping("/daily")
    public Map<String, Object> daily(@RequestParam String symbol,
                                     @RequestParam(required = false) Integer days,
                                     @RequestParam(required = false) LocalDate start_date,
                                     @RequestParam(required = false) LocalDate end_date) {
        // 区间模式要求起止齐全（api-contract §2.3：start_date+end_date 二选一形态）
        if (days == null && (start_date == null || end_date == null)) {
            if (start_date != null || end_date != null) {
                throw new com.alibaba.cola.exception.BizException("KLINE-001",
                        "区间查询需同时提供 start_date 与 end_date");
            }
            days = 120;
        }
        KlineDailyQryExe.Result result = days != null
                ? klineDailyQryExe.query(symbol, days)
                : klineDailyQryExe.query(symbol, start_date, end_date);

        List<Map<String, Object>> rows = new ArrayList<>();
        for (KlineRow r : result.rows()) {
            // 保持 TSP 字段顺序；null 字段不输出（原生 JSON 语义：未披露不补零）
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("symbol", r.symbol());
            row.put("date", r.date().toString());
            row.put("open", r.open());
            row.put("high", r.high());
            row.put("low", r.low());
            row.put("close", r.close());
            if (r.volume() != null) {
                row.put("volume", r.volume());
            }
            if (r.amount() != null) {
                row.put("amount", r.amount());
            }
            rows.add(row);
        }
        return Map.of("symbol", result.symbol(), "rows", rows);
    }
}
