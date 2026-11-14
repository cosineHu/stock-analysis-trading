package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.market.executor.IndexQuoteQryExe;
import com.cosine.stock.client.exception.MonitorErrors;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 指数行情端点族（用户反馈 2026-09-13「指数板块日K加载失败」——vendored Indices 页
 * 三调用此前后端零实现 404）：
 * <pre>
 * GET  /api/index/daily?symbol=&days=|start_date=&end_date=  → 日K（kline_index_daily）
 * GET  /api/index/minute?symbol=&date=                      → 分钟线（未接线，诚实空面）
 * POST /api/index/sync_daily?days=                          → 同步（语义拒绝，管道承载）
 * </pre>
 * 数据面 = kline_index_daily parquet（盘后管道同步产物，与 /api/intraday/indices 同源）；
 * 名称解析复用 {@link IndexQuoteQryExe#CORE_INDEX_NAMES} 链。source 如实标注
 * parquet（不冒充实时源）。minute 未接线（无分钟数据源）→ 200 空 rows + source
 * 声明，不 404 不造数（ADR-0003）。
 */
@RestController
@RequestMapping("/api/index")
public class IndexTspController {

    private static final int MIN_DAYS = 1;
    private static final int MAX_DAYS = 1826;

    private final ParquetKlineRepository indexKline;
    private final IndexQuoteQryExe indexQuotes;

    public IndexTspController(@Qualifier("parquetIndexKlineRepository") ParquetKlineRepository indexKline,
                              IndexQuoteQryExe indexQuotes) {
        this.indexKline = indexKline;
        this.indexQuotes = indexQuotes;
    }

    /** 指数日K（days 或 start/end 二选一；rows 日期升序）。 */
    @GetMapping("/daily")
    public Map<String, Object> daily(@RequestParam String symbol,
                                     @RequestParam(required = false) Integer days,
                                     @RequestParam(required = false) String start_date,
                                     @RequestParam(required = false) String end_date) {
        String thscode = normalizeSymbol(symbol);
        List<ParquetKlineRepositoryRow> rows;
        if (start_date != null && !start_date.isBlank()) {
            LocalDate start = parseDate(start_date);
            LocalDate end = parseDate(end_date);
            if (start == null || end == null) {
                throw MonitorErrors.abnormalParamInvalid("start_date/end_date must be YYYY-MM-DD");
            }
            rows = ParquetKlineRepositoryRow.of(indexKline.readDaily(thscode, start, end));
        } else {
            int n = days == null ? 120 : days;
            if (n < MIN_DAYS || n > MAX_DAYS) {
                throw MonitorErrors.abnormalParamInvalid("days must be within " + MIN_DAYS + ".." + MAX_DAYS);
            }
            rows = ParquetKlineRepositoryRow.of(indexKline.readDaily(thscode, n));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", thscode);
        body.put("name", indexQuotes.displayName(thscode));
        body.put("rows", rows);
        body.put("source", "parquet:kline_index_daily");
        return body;
    }

    /**
     * 指数分钟线：分钟数据源未接线（能力矩阵 full_minute 如实 false）——
     * 200 空 rows 诚实空面（页面空态渲染），不 404 不造数（ADR-0003）。
     */
    @GetMapping("/minute")
    public Map<String, Object> minute(@RequestParam String symbol,
                                      @RequestParam(required = false) String date) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", normalizeSymbol(symbol));
        body.put("name", indexQuotes.displayName(normalizeSymbol(symbol)));
        body.put("date", date == null ? null : date);
        body.put("rows", List.of());
        body.put("source", "unavailable");
        return body;
    }

    /**
     * 指数日K同步：维护操作守门口径（parity 清扫同款）——数据同步由盘后管道
     * 承载（kline_index_daily 随管道增量），此处不做手工触发面（防误删/重复写）。
     */
    @PostMapping("/sync_daily")
    public Map<String, Object> syncDaily(@RequestParam(required = false) Integer days) {
        return Map.of("ok", false,
                "note", "指数日K由盘后管道自动增量同步（重载/管道 run 承载），无手工端点");
    }

    private static String normalizeSymbol(String raw) {
        if (raw == null || raw.isBlank()) {
            throw MonitorErrors.abnormalParamInvalid("symbol is required");
        }
        String s = raw.trim().toUpperCase();
        if (s.matches("^\\d{6}$")) {
            return s;
        }
        if (s.matches("^\\d{6}\\.(SH|SZ|BJ)$")) {
            return s;
        }
        throw MonitorErrors.abnormalParamInvalid("symbol must be 6 digits with optional .SH/.SZ/.BJ");
    }

    private static LocalDate parseDate(String raw) {
        try {
            return raw == null || raw.isBlank() ? null : LocalDate.parse(raw.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** K 线行投影（snake_case，vendored KlineRow 消费）。 */
    private record ParquetKlineRepositoryRow(String date, double open, double high, double low,
                                             double close, Double volume, Double amount) {

        static List<ParquetKlineRepositoryRow> of(List<KlineRow> rows) {
            List<ParquetKlineRepositoryRow> out = new ArrayList<>(rows.size());
            for (var r : rows) {
                out.add(new ParquetKlineRepositoryRow(r.date().toString(), r.open(), r.high(),
                        r.low(), r.close(), r.volume(), r.amount()));
            }
            return out;
        }
    }
}
