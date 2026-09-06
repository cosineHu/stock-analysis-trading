package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.kline.executor.KlineDailyQryExe;
import com.cosine.stock.app.realtime.executor.MinuteKlineQryExe;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MinuteKlineRow;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TSP 兼容 K线端点（ADR-0006 双风格：本包返回原生 JSON，不走 COLA Response 包装）。
 * GET  /api/kline/daily?symbol=&days= | &start_date=&end_date
 * POST /api/kline/minute-batch  体 {symbols, date?, prefer_local?, since?}
 * 响应形状见 docs/api-contract.md §2.3；symbol 出入参均为 thscode。
 */
@RestController
@RequestMapping("/api/kline")
public class KlineTspController {

    /** MinuteKlineRow.datetime 输出形态（TSP 分钟K行 "yyyy-MM-dd HH:mm"）。 */
    static final DateTimeFormatter MINUTE_DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final KlineDailyQryExe klineDailyQryExe;
    private final MinuteKlineQryExe minuteKlineQryExe;

    public KlineTspController(KlineDailyQryExe klineDailyQryExe, MinuteKlineQryExe minuteKlineQryExe) {
        this.klineDailyQryExe = klineDailyQryExe;
        this.minuteKlineQryExe = minuteKlineQryExe;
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

    /**
     * POST /api/kline/minute-batch（api-contract §2.3 [M1]）。
     * 体：{symbols: string[]; date?: string; prefer_local?: true; since?: string}
     * 响应：{data: Record<string, MinuteKlineRow[]>, full_minute_local?, incremental?}。
     */
    @PostMapping("/minute-batch")
    public Map<String, Object> minuteBatch(@RequestBody MinuteBatchCmd cmd) {
        if (cmd == null || cmd.symbols() == null || cmd.symbols().isEmpty()) {
            throw new com.alibaba.cola.exception.BizException("KLINE-002", "symbols is required");
        }
        LocalDateTime since = cmd.since() == null || cmd.since().isBlank()
                ? null : LocalDateTime.parse(cmd.since(), MINUTE_DATETIME);
        MinuteKlineQryExe.Result result = minuteKlineQryExe.batch(
                cmd.symbols(), cmd.date(), Boolean.TRUE.equals(cmd.prefer_local()), since);

        Map<String, Object> data = new LinkedHashMap<>();
        result.data().forEach((symbol, rows) -> data.put(symbol, minuteRows(rows)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", data);
        body.put("full_minute_local", result.fullMinuteLocal());
        body.put("incremental", result.incremental());
        return body;
    }

    private static List<Map<String, Object>> minuteRows(List<MinuteKlineRow> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MinuteKlineRow r : rows) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("datetime", r.datetime().format(MINUTE_DATETIME));
            row.put("open", r.open());
            row.put("high", r.high());
            row.put("low", r.low());
            row.put("close", r.close());
            row.put("volume", r.volume());
            row.put("amount", r.amount());
            out.add(row);
        }
        return out;
    }

    record MinuteBatchCmd(List<String> symbols, LocalDate date, Boolean prefer_local, String since) {
    }
}
