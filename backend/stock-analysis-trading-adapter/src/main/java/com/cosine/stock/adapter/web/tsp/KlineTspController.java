package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.kline.executor.KlineDailyQryExe;
import com.cosine.stock.app.realtime.executor.MinuteKlineQryExe;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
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
import java.util.Locale;
import java.util.Map;

/**
 * TSP 兼容 K线端点（ADR-0006 双风格：本包返回原生 JSON，不走 COLA Response 包装）。
 * GET  /api/kline/daily?symbol=&days= | &start_date=&end_date
 * GET  /api/kline/daily/latest?symbol=          （票19）
 * POST /api/kline/daily-batch  体 {symbols, days=12}（票19）
 * POST /api/kline/minute-batch  体 {symbols, date?, prefer_local?, since?}
 * GET  /api/kline/minute?symbol=&date?=&live?   （票19；live 仅兼容透传，行为同本地优先）
 * GET  /api/kline/minute-range?symbol=&days=10  （票19，仅本地分区）
 * GET  /api/kline/instruments/search?q=&limit=20&asset_types?（票19，名称以 symbol 兜底）
 * POST /api/kline/instruments/names 体 [symbol...]（票19）
 * 响应形状见 docs/api-contract.md §2.3；symbol 出入参均为 thscode。
 */
@RestController
@RequestMapping("/api/kline")
public class KlineTspController {

    /** MinuteKlineRow.datetime 输出形态（TSP 分钟K行 "yyyy-MM-dd HH:mm"）。 */
    static final DateTimeFormatter MINUTE_DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final KlineDailyQryExe klineDailyQryExe;
    private final MinuteKlineQryExe minuteKlineQryExe;
    private final TspInstrumentCatalog instrumentCatalog;
    private final com.cosine.stock.app.market.executor.MinuteGapScanExe minuteGapScanExe;

    public KlineTspController(KlineDailyQryExe klineDailyQryExe,
                              MinuteKlineQryExe minuteKlineQryExe,
                              TspInstrumentCatalog instrumentCatalog,
                              com.cosine.stock.app.market.executor.MinuteGapScanExe minuteGapScanExe) {
        this.klineDailyQryExe = klineDailyQryExe;
        this.minuteKlineQryExe = minuteKlineQryExe;
        this.instrumentCatalog = instrumentCatalog;
        this.minuteGapScanExe = minuteGapScanExe;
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

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", result.symbol());
        body.put("rows", dailyRows(result.rows()));
        return body;
    }

    /**
     * GET /api/kline/daily/latest（票19，api-contract §2.3）。
     * 本地最新一行为「当前已知最新」；无数据 → {row:null, source:'none'}。
     */
    @GetMapping("/daily/latest")
    public Map<String, Object> dailyLatest(@RequestParam String symbol) {
        KlineDailyQryExe.Result result = klineDailyQryExe.query(symbol, 1);
        KlineDailyQryExe.Row last = result.rows().isEmpty()
                ? null : result.rows().get(result.rows().size() - 1);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", result.symbol());
        body.put("row", last == null ? null : dailyRow(last));
        body.put("source", last == null ? "none" : "live");
        return body;
    }

    /** POST /api/kline/daily-batch（票19）：{data: Record<symbol, KlineRow[]>}。 */
    @PostMapping("/daily-batch")
    public Map<String, Object> dailyBatch(@RequestBody DailyBatchCmd cmd) {
        if (cmd == null || cmd.symbols() == null || cmd.symbols().isEmpty()) {
            throw new com.alibaba.cola.exception.BizException("KLINE-003", "symbols is required");
        }
        int days = cmd.days() == null ? 12 : cmd.days();
        Map<String, Object> data = new LinkedHashMap<>();
        for (String symbol : cmd.symbols()) {
            KlineDailyQryExe.Result result = klineDailyQryExe.query(symbol, days);
            data.put(result.symbol(), dailyRows(result.rows()));
        }
        return Map.of("data", data);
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

    /**
     * GET /api/kline/minute（票19）：单标的单日分时；缺 date 即当日。
     * 本地优先，未命中回源 TickFlow 并落盘；live 参数仅兼容透传（行为一致）。
     */
    @GetMapping("/minute")
    public Map<String, Object> minute(@RequestParam String symbol,
                                      @RequestParam(required = false) LocalDate date,
                                      @RequestParam(required = false) String live) {
        MinuteKlineQryExe.Result result = minuteKlineQryExe.batch(List.of(symbol), date, true, null);
        Map.Entry<String, List<MinuteKlineRow>> entry = result.data().isEmpty()
                ? Map.entry(symbol, List.<MinuteKlineRow>of())
                : result.data().entrySet().iterator().next();
        LocalDate targetDate = date != null ? date : LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", entry.getKey());
        body.put("date", entry.getValue().isEmpty() ? null : targetDate.toString());
        body.put("rows", minuteRows(entry.getValue()));
        body.put("source", entry.getValue().isEmpty() ? "none" : "local");
        body.put("asset_type", "stock");
        body.put("price_limit", null);
        body.put("prev_close", null);
        return body;
    }

    /** GET /api/kline/minute-range（票19）：最近 N 个有本地分区的分时交易日，仅本地不回源。 */
    @GetMapping("/minute-range")
    public Map<String, Object> minuteRange(@RequestParam String symbol,
                                           @RequestParam(required = false) Integer days) {
        int requestedDays = days == null ? 10 : days;
        List<MinuteKlineQryExe.Session> sessions = minuteKlineQryExe.range(symbol, requestedDays);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", symbol);
        body.put("asset_type", "stock");
        body.put("requested_days", requestedDays);
        List<Map<String, Object>> sessionMaps = new ArrayList<>();
        for (MinuteKlineQryExe.Session s : sessions) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", s.date());
            m.put("prev_close", s.prevClose());
            m.put("rows", minuteRows(s.rows()));
            sessionMaps.add(m);
        }
        body.put("sessions", sessionMaps);
        body.put("source", sessionMaps.isEmpty() ? "none" : "local");
        return body;
    }

    /** GET /api/kline/instruments/search（票19）：本地目录 contains 过滤；asset_types M1 忽略。 */
    @GetMapping("/instruments/search")
    public Map<String, Object> instrumentSearch(@RequestParam String q,
                                                @RequestParam(required = false) Integer limit,
                                                @RequestParam(required = false) String asset_types) {
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        int cap = limit == null ? 20 : limit;
        List<Map<String, Object>> results = new ArrayList<>();
        for (TspInstrumentCatalog.Entry e : instrumentCatalog.entries()) {
            if (results.size() >= cap) {
                break;
            }
            if (!needle.isEmpty()
                    && !e.symbol().toLowerCase(Locale.ROOT).contains(needle)
                    && !e.name().toLowerCase(Locale.ROOT).contains(needle)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("symbol", e.symbol());
            item.put("name", e.name());
            item.put("code", e.code());
            item.put("asset_type", e.assetType());
            results.add(item);
        }
        return Map.of("results", results);
    }

    /** POST /api/kline/instruments/names（票19）：体为裸 symbol 数组 → {names:{sym:name}}。 */
    @PostMapping("/instruments/names")
    public Map<String, Object> instrumentNames(@RequestBody List<String> symbols) {
        Map<String, String> names = new LinkedHashMap<>();
        if (symbols != null) {
            Map<String, TspInstrumentCatalog.Entry> bySymbol = new LinkedHashMap<>();
            for (TspInstrumentCatalog.Entry e : instrumentCatalog.entries()) {
                bySymbol.put(e.symbol(), e);
            }
            for (String symbol : symbols) {
                TspInstrumentCatalog.Entry e = bySymbol.get(symbol);
                names.put(symbol, e == null ? symbol : e.name());
            }
        }
        return Map.of("names", names);
    }

    private static List<Map<String, Object>> dailyRows(List<KlineDailyQryExe.Row> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (KlineDailyQryExe.Row r : rows) {
            out.add(dailyRow(r));
        }
        return out;
    }

    /**
     * KlineRow 输出（api-contract §2.3）：前复权 OHLCV + 指标列
     * （票 M2-04：ma5/10/20/30/60、vol_ma5/vol_ratio_5d/change_pct、
     * macd_dif/dea/hist、rsi_6/14/24（契约点名 rsi_14）、boll_upper/lower、
     * kdj_k/d/j、atr_14）。null 字段不输出（原生 JSON 语义：未披露不补零，
     * 契约「缺失列省略」）。
     */
    private static Map<String, Object> dailyRow(KlineDailyQryExe.Row r) {
        KlineRow k = r.kline();
        // 保持 TSP 字段顺序；null 字段不输出（原生 JSON 语义：未披露不补零）
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", k.symbol());
        row.put("date", k.date().toString());
        row.put("open", k.open());
        row.put("high", k.high());
        row.put("low", k.low());
        row.put("close", k.close());
        if (k.volume() != null) {
            row.put("volume", k.volume());
        }
        if (k.amount() != null) {
            row.put("amount", k.amount());
        }
        TrendBasicIndicators t = r.trend();
        putIfNotNull(row, "change_pct", t.changePct());
        putIfNotNull(row, "ma5", t.ma5());
        putIfNotNull(row, "ma10", t.ma10());
        putIfNotNull(row, "ma20", t.ma20());
        putIfNotNull(row, "ma30", t.ma30());
        putIfNotNull(row, "ma60", t.ma60());
        putIfNotNull(row, "vol_ma5", t.volMa5());
        putIfNotNull(row, "vol_ratio_5d", t.volRatio5d());
        OscillatorVolatilityIndicators o = r.oscillator();
        putIfNotNull(row, "macd_dif", o.macdDif());
        putIfNotNull(row, "macd_dea", o.macdDea());
        putIfNotNull(row, "macd_hist", o.macdHist());
        putIfNotNull(row, "rsi_6", o.rsi6());
        putIfNotNull(row, "rsi_14", o.rsi14());
        putIfNotNull(row, "rsi_24", o.rsi24());
        putIfNotNull(row, "boll_upper", o.bollUpper());
        putIfNotNull(row, "boll_lower", o.bollLower());
        putIfNotNull(row, "kdj_k", o.kdjK());
        putIfNotNull(row, "kdj_d", o.kdjD());
        putIfNotNull(row, "kdj_j", o.kdjJ());
        putIfNotNull(row, "atr_14", o.atr14());
        return row;
    }

    private static void putIfNotNull(Map<String, Object> row, String key, Double value) {
        if (value != null) {
            row.put(key, value);
        }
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

    record DailyBatchCmd(List<String> symbols, Integer days) {
    }

    /**
     * GET /api/kline/minute-gaps：分钟数据完整性体检（上游 {@code minute_gaps} 对偶）。
     *
     * <p><b>只读本地分区</b>，不发网络请求——体检回答「手上的分钟数据完整吗」，
     * 不是「源上有没有」。判据与上游同口径（整日 240 根、容差 0.9 即少于 216 根算残缺、
     * 当日未收盘按已过分钟折算、零成交且日线无证据的标的日排除）。
     */
    @GetMapping("/minute-gaps")
    public Map<String, Object> minuteGaps(@RequestParam(required = false) String symbols,
                                          @RequestParam(required = false) String dates,
                                          @RequestParam(defaultValue = "2000") int limit) {
        var report = minuteGapScanExe.scan(csv(symbols), csv(dates), limit);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", report.status());
        body.put("scanned_dates", report.scannedDates());
        body.put("scanned_symbols", report.scannedSymbols());
        body.put("complete_dates", report.completeDates());
        body.put("inactive_symbol_days", report.inactiveSymbolDays());
        List<Map<String, Object>> gaps = new ArrayList<>();
        for (var g : report.gaps()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("symbol", g.symbol());
            row.put("date", g.date());
            row.put("actual_bars", g.actualBars());
            row.put("expected_bars", g.expectedBars());
            row.put("missing_bars", g.missingBars());
            row.put("first_time", g.firstTime());
            row.put("last_time", g.lastTime());
            gaps.add(row);
        }
        body.put("gaps", gaps);
        body.put("summary_by_date", report.summaryByDate());
        body.put("truncated", report.truncated());
        body.put("limit", report.limit());
        return body;
    }

    /**
     * POST /api/kline/repair_minute_gaps：按 (symbol, date) 重新拉取补齐。
     *
     * <p>需要分钟抓数管道（按标的按日回补 + 任务化进度），本仓只有增量落盘能力，
     * 没有按日期回补的取数面 → 如实拒绝。体检面（GET）仍然可用，用户能看到缺什么。
     */
    @PostMapping("/repair_minute_gaps")
    public Map<String, Object> repairMinuteGaps() {
        throw new com.alibaba.cola.exception.BizException("KLINE-501",
                "分钟缺口回补需要按日期抓数管道，本部署未建；体检结果（GET /api/kline/minute-gaps）可查");
    }

    /**
     * POST /api/kline/sync：按标的补拉指定天数的日线。
     *
     * <p>本仓日线由盘后管道统一落盘，没有按标的按需回补的取数面 → 如实拒绝。
     */
    @PostMapping("/sync")
    public Map<String, Object> syncDaily() {
        throw new com.alibaba.cola.exception.BizException("KLINE-501",
                "按标的回补日线需要按需取数面，本部署未建；日线由盘后管道统一落盘");
    }

    /** 逗号分隔 → 列表（空白与空项丢弃）。 */
    private static List<String> csv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String item : raw.split(",")) {
            if (!item.isBlank()) {
                out.add(item.trim());
            }
        }
        return out;
    }
}
