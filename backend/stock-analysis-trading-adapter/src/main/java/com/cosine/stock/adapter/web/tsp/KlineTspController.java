package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.kline.executor.DailyKlineSyncExe;
import com.cosine.stock.app.kline.executor.KlineDailyQryExe;
import com.cosine.stock.app.kline.executor.MinuteGapRepairExe;
import com.cosine.stock.app.market.executor.MinuteGapScanExe;
import com.cosine.stock.app.paper.PaperRules;
import com.cosine.stock.app.realtime.executor.MinuteKlineQryExe;
import com.cosine.stock.domain.indicator.LimitSignalRow;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * TSP 兼容 K线端点（ADR-0006 双风格：本包返回原生 JSON，不走 COLA Response 包装）。
 * GET  /api/kline/daily?symbol=&days= | &start_date=&end_date
 * GET  /api/kline/daily/latest?symbol=          （票19）
 * POST /api/kline/daily-batch  体 {symbols, days=12}（票19）
 * POST /api/kline/minute-batch  体 {symbols, date?, prefer_local?, since?}
 * GET  /api/kline/minute?symbol=&date?=&live?   （票19；live 仅兼容透传，行为同本地优先）
 * GET  /api/kline/minute-range?symbol=&days=10  （票19，仅本地分区）
 * GET  /api/kline/minute-gaps                    （分钟数据完整性体检，只读本地分区）
 * POST /api/kline/repair_minute_gaps             体 {targets:[{symbol,date}]} | {symbols:[]}（分钟缺口定向补拉，任务化）
 * POST /api/kline/sync?symbol=&days=250          （按标的按需回补日线）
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
    private final MinuteGapScanExe minuteGapScanExe;
    private final DailyKlineSyncExe dailyKlineSync;
    private final MinuteGapRepairExe minuteGapRepair;
    private final ParquetInstrumentsRepository instruments;

    public KlineTspController(KlineDailyQryExe klineDailyQryExe,
                              MinuteKlineQryExe minuteKlineQryExe,
                              TspInstrumentCatalog instrumentCatalog,
                              MinuteGapScanExe minuteGapScanExe,
                              DailyKlineSyncExe dailyKlineSync,
                              MinuteGapRepairExe minuteGapRepair,
                              ParquetInstrumentsRepository instruments) {
        this.klineDailyQryExe = klineDailyQryExe;
        this.minuteKlineQryExe = minuteKlineQryExe;
        this.instrumentCatalog = instrumentCatalog;
        this.minuteGapScanExe = minuteGapScanExe;
        this.dailyKlineSync = dailyKlineSync;
        this.minuteGapRepair = minuteGapRepair;
        this.instruments = instruments;
    }

    @GetMapping("/daily")
    public Map<String, Object> daily(@RequestParam String symbol,
                                     @RequestParam(required = false) Integer days,
                                     @RequestParam(required = false) LocalDate start_date,
                                     @RequestParam(required = false) LocalDate end_date) {
        // M94：symbol 形状非法 → 400（此前 Thscode.normalize 抛 IAE 未捕获 → 500，
        // 客户端会当服务端故障重试/告警，实际是自己传错了）
        if (!Thscode.isValid(symbol)) {
            throw new BizException("PARAM-INVALID",
                    "symbol 非法（须 6 位数字或 000000.SH/.SZ/.BJ）: " + symbol);
        }
        // 区间模式要求起止齐全（api-contract §2.3：start_date+end_date 二选一形态）
        if (days == null && (start_date == null || end_date == null)) {
            if (start_date != null || end_date != null) {
                throw new BizException("KLINE-001",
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
        // M94：symbol 形状非法 → 400（此前 IAE 未捕获 → 500）
        if (!Thscode.isValid(symbol)) {
            throw new BizException("PARAM-INVALID",
                    "symbol 非法（须 6 位数字或 000000.SH/.SZ/.BJ）: " + symbol);
        }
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
            throw new BizException("KLINE-003", "symbols is required");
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
     * 响应：{data: Record<string, MinuteKlineRow[]>, full_minute_local?, incremental?,
     * truncated?}——truncated = 回源失败降级空行的标的（M154 对齐上游 bf7766918：
     * 单只限速/网络失败不再 500 废整批，缺谁如实列出）。
     */
    @PostMapping("/minute-batch")
    public Map<String, Object> minuteBatch(@RequestBody MinuteBatchCmd cmd) {
        if (cmd == null || cmd.symbols() == null || cmd.symbols().isEmpty()) {
            throw new BizException("KLINE-002", "symbols is required");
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
        body.put("truncated", result.truncated());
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
        // M94：symbol 形状非法 → 400（此前 IAE 未捕获 → 500）
        if (!Thscode.isValid(symbol)) {
            throw new BizException("PARAM-INVALID",
                    "symbol 非法（须 6 位数字或 000000.SH/.SZ/.BJ）: " + symbol);
        }
        MinuteKlineQryExe.Result result = minuteKlineQryExe.batch(List.of(symbol), date, true, null);
        Map.Entry<String, List<MinuteKlineRow>> entry = result.data().isEmpty()
                ? Map.entry(symbol, List.<MinuteKlineRow>of())
                : result.data().entrySet().iterator().next();
        LocalDate targetDate = date != null ? date : LocalDate.now(ZoneId.of("Asia/Shanghai"));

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
        // M94：symbol 形状非法 → 400（此前 IAE 未捕获 → 500）
        if (!Thscode.isValid(symbol)) {
            throw new BizException("PARAM-INVALID",
                    "symbol 非法（须 6 位数字或 000000.SH/.SZ/.BJ）: " + symbol);
        }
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

    /**
     * GET /api/kline/instruments/search（票19；checkpoint §三十六起 asset_types
     * 落地）：本地目录 contains 过滤。缺省 stock 保持既有调用方行为（上游
     * 「默认只搜股票」同语义）；自选等场景传 asset_types=stock,etf 一并搜出。
     */
    @GetMapping("/instruments/search")
    public Map<String, Object> instrumentSearch(@RequestParam String q,
                                                @RequestParam(required = false) Integer limit,
                                                @RequestParam(required = false) String asset_types) {
        java.util.Set<String> wanted = parseAssetTypes(asset_types);
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        int cap = limit == null ? 20 : limit;
        List<Map<String, Object>> results = new ArrayList<>();
        for (TspInstrumentCatalog.Entry e : instrumentCatalog.entries()) {
            if (results.size() >= cap) {
                break;
            }
            if (!wanted.contains(e.assetType())) {
                continue;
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

    /** asset_types 逗号分隔白名单（stock|etf|index；空/全非法 → stock 缺省）。 */
    private static java.util.Set<String> parseAssetTypes(String assetTypes) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (assetTypes != null) {
            for (String t : assetTypes.split(",")) {
                String v = t.trim().toLowerCase(Locale.ROOT);
                if (v.equals("stock") || v.equals("etf") || v.equals("index")) {
                    out.add(v);
                }
            }
        }
        return out.isEmpty() ? java.util.Set.of("stock") : out;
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
        return klineRowView(r.kline(), r.trend(), r.oscillator(), r.raw(), r.limits());
    }

    /**
     * KlineRow + 双族指标 → JSON 行（KlineDailyQryExe.Row 与 IndexDailyQryExe.Row
     * 共用投影，checkpoint §三十三；字段序/null 省略语义见上方 javadoc）。
     */
    static Map<String, Object> klineRowView(KlineRow k, TrendBasicIndicators t,
                                            OscillatorVolatilityIndicators o) {
        return klineRowView(k, t, o, null, null);
    }

    /**
     * M53 扩展：个股面附未复权三价 + 判定价/四信号列（TSP /daily 全量 enriched
     * 投影镜像；vendor StockDailyKChart 板/炸/跌/翘标记与 watchlist 涨跌停价列
     * 消费）。raw/limits 为 null（index/ETF 面）时整块不出——契约键缺席即 vendor
     * 回退无标记，与上游 ETF「无涨跌停限制」哨兵语义等价的保守形态。
     */
    static Map<String, Object> klineRowView(KlineRow k, TrendBasicIndicators t,
                                            OscillatorVolatilityIndicators o,
                                            KlineRow raw, LimitSignalRow limits) {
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
        if (raw != null) {
            row.put("raw_high", raw.high());
            row.put("raw_low", raw.low());
            row.put("raw_close", raw.close());
        }
        if (limits != null) {
            putIfNotNull(row, "limit_up_price", limits.limitUpPrice());
            putIfNotNull(row, "limit_down_price", limits.limitDownPrice());
            row.put("consecutive_limit_ups", limits.consecutiveUps());
            row.put("consecutive_limit_downs", limits.consecutiveDowns());
            row.put("signal_limit_up", limits.signalLimitUp());
            row.put("signal_limit_down", limits.signalLimitDown());
            row.put("signal_broken_limit_up", limits.signalBrokenLimitUp());
            row.put("signal_limit_down_recovery", limits.signalLimitDownRecovery());
        }
        putIfNotNull(row, "change_pct", t.changePct());
        putIfNotNull(row, "ma5", t.ma5());
        putIfNotNull(row, "ma10", t.ma10());
        putIfNotNull(row, "ma20", t.ma20());
        putIfNotNull(row, "ma30", t.ma30());
        putIfNotNull(row, "ma60", t.ma60());
        putIfNotNull(row, "vol_ma5", t.volMa5());
        putIfNotNull(row, "vol_ratio_5d", t.volRatio5d());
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
     * POST /api/kline/repair_minute_gaps：定向批量补拉缺口（撤 KLINE-501 repair 半边）。
     *
     * <p>体 {@code {targets:[{symbol,date}]}}（1..2000 条）或 legacy {@code {symbols:[...]}}
     * （最近 10 天窗口）。体形状校验逐条对齐上游 api/kline.py repair_minute_gaps
     * （400 文案逐字），通过后任务化执行（{@link com.cosine.stock.app.kline.executor.MinuteGapRepairExe}，
     * PipelineJobStore 单飞行）回 {@code {status:"started", job_id}}——前端 invalidate
     * pipelineJobs 后走 GET /api/pipeline/jobs 轮询。源窗口外的历史缺口补不回来，
     * 以复查结果为准（上游同语义，不承诺补齐）。
     */
    @PostMapping("/repair_minute_gaps")
    public Map<String, Object> repairMinuteGaps(
            @RequestBody(required = false) Map<String, Object> body) {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        int maxRows = MinuteGapRepairExe.MAX_GAP_ROWS;
        List<String> symbols;
        Map<LocalDate, List<String>> targets = null;
        if (body != null && body.containsKey("targets")) {
            Object rawTargets = body.get("targets");
            if (body.containsKey("symbols") || !(rawTargets instanceof List<?> list)
                    || list.isEmpty() || list.size() > maxRows) {
                throw new BizException("KLINE-004",
                        "targets 必须单独传入 1 至 " + maxRows + " 条缺口");
            }
            targets = new LinkedHashMap<>();
            for (Object raw : list) {
                if (!(raw instanceof Map<?, ?> target) || !(target.get("symbol") instanceof String symbol)
                        || symbol.isBlank()) {
                    throw new BizException("KLINE-004", "缺口必须包含有效标的代码");
                }
                Object rawDate = target.get("date");
                String value = rawDate instanceof String text ? text : null;
                LocalDate day;
                try {
                    day = LocalDate.parse(value == null ? "" : value);
                } catch (RuntimeException e) {
                    throw new BizException("KLINE-004", "缺口日期必须为 YYYY-MM-DD");
                }
                if (!day.toString().equals(value) || day.isAfter(today)) {
                    throw new BizException("KLINE-004",
                            "缺口日期必须为 YYYY-MM-DD 且不能在未来");
                }
                targets.computeIfAbsent(day, d -> new ArrayList<>()).add(symbol.trim());
            }
            // 组内去重（上游 dict.fromkeys 保序同语义）
            targets.replaceAll((d, group) -> group.stream().distinct().toList());
            symbols = targets.values().stream().flatMap(List::stream).distinct().toList();
        } else {
            Object rawSymbols = body == null ? null : body.get("symbols");
            if (!(rawSymbols instanceof List<?> list) || list.isEmpty() || list.size() > maxRows) {
                throw new BizException("KLINE-004",
                        "symbols 必须是 1 至 " + maxRows + " 只标的的列表");
            }
            List<String> parsed = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof String symbol) || symbol.isBlank()) {
                    throw new BizException("KLINE-004", "标的代码必须是非空字符串");
                }
                parsed.add(symbol.trim());
            }
            symbols = parsed.stream().distinct().toList();
        }
        requireStockOnly(symbols);
        return targets != null
                ? minuteGapRepair.startTargetedRepair(targets)
                : minuteGapRepair.startRecentRepair(symbols);
    }

    /**
     * POST /api/kline/sync?symbol=&days=250：按标的按需回补日线（撤 KLINE-501 sync 半边）。
     *
     * <p>复用 {@link com.cosine.stock.app.kline.executor.DailyKlineSyncExe}（SYSTEM 链
     * key：env → 凭证池 → free-api 通道），同步执行回 {@code {symbol, rows_written}}
     * （上游 api/kline.py sync_symbol 同形；days 上下限同 FastAPI ge=10 le=2000）。
     */
    @PostMapping("/sync")
    public Map<String, Object> syncDaily(@RequestParam String symbol,
                                         @RequestParam(defaultValue = "250") int days) {
        if (days < 10 || days > 2000) {
            throw new BizException("KLINE-006", "days 取值范围为 10 至 2000");
        }
        int rows = dailyKlineSync.sync(List.of(symbol), days);
        return Map.of("symbol", symbol, "rows_written", rows);
    }

    /** 分钟缺口补拉仅支持股票（上游 resolve_asset_type 同语义；目录面缺失按前缀规则兜底）。 */
    private void requireStockOnly(List<String> symbols) {
        Map<String, ParquetInstrumentsRepository.InstrumentRow>
                catalog = instruments.all();
        for (String symbol : symbols) {
            var row = catalog.get(symbol);
            String type = row != null && row.type() != null && !row.type().isBlank()
                    ? row.type() : PaperRules.assetTypeOf(symbol);
            if (!"stock".equals(type)) {
                throw new BizException("KLINE-005",
                        "分钟缺口补拉仅支持股票, ETF 和指数请使用各自的数据入口");
            }
        }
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
