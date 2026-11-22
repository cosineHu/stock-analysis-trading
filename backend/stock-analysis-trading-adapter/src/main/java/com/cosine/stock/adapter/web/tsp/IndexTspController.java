package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.kline.executor.IndexDailyQryExe;
import com.cosine.stock.app.kline.executor.IndexDailySyncExe;
import com.cosine.stock.app.market.executor.IndexMinuteQryExe;
import com.cosine.stock.client.exception.MonitorErrors;
import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 指数行情端点族（checkpoint §三十三；上游 app/api/indices.py 对偶）：
 * <pre>
 * GET  /api/index/daily?symbol=&days=|start_date=&end_date=  → 日K + 现算指标
 *       （kline_index_daily 直读 + 双族指标查询面现算，行形状同 §2.3 KlineRow；
 *        source 如实标注 parquet，不冒充实时源；不臆造 live 拉取面——上游
 *        本地缺失时的 live fallback 属增强，本仓以 sync_daily 管道面承接）
 * GET  /api/index/minute?symbol=&date=                       → 分钟线（M71 接线：最新会话
 *       东财 klt=1 主源 + 腾讯分时兜底，IndexMinuteQryExe last-good 平滑；
 *       契约键 symbol/name/date/rows/source + pre_close 昨收基准）
 * POST /api/index/sync_instruments                           → 指数标的目录同步
 * POST /api/index/sync_daily?days=365                        → 指数日K同步（上游同形）
 * </pre>
 * 名称/index_info 解析：instruments_index 目录（§三十三 sync_instruments 产物）
 * → 缺档回 symbol 兜底。历史分钟（date 参数）→ 200 空 rows + source=unavailable
 * 如实声明，不 404 不造数（ADR-0003）。
 */
@RestController
@RequestMapping("/api/index")
public class IndexTspController {

    private static final int MIN_DAYS = 1;
    private static final int MAX_DAYS = 1826;

    private final IndexDailyQryExe indexDailyQry;
    private final IndexDailySyncExe indexDailySync;
    private final IndexMinuteQryExe indexMinuteQry;

    public IndexTspController(IndexDailyQryExe indexDailyQry, IndexDailySyncExe indexDailySync,
                              IndexMinuteQryExe indexMinuteQry) {
        this.indexDailyQry = indexDailyQry;
        this.indexDailySync = indexDailySync;
        this.indexMinuteQry = indexMinuteQry;
    }

    /** 指数日K（days 或 start/end 二选一；rows 日期升序 + 现算指标列）。 */
    @GetMapping("/daily")
    public Map<String, Object> daily(@RequestParam String symbol,
                                     @RequestParam(required = false) Integer days,
                                     @RequestParam(required = false) String start_date,
                                     @RequestParam(required = false) String end_date) {
        String thscode = normalizeSymbol(symbol);
        IndexDailyQryExe.Result result;
        if (start_date != null && !start_date.isBlank()) {
            LocalDate start = parseDate(start_date);
            LocalDate end = parseDate(end_date);
            if (start == null || end == null) {
                throw MonitorErrors.abnormalParamInvalid("start_date/end_date must be YYYY-MM-DD");
            }
            result = indexDailyQry.query(thscode, start, end);
        } else {
            int n = days == null ? 120 : days;
            if (n < MIN_DAYS || n > MAX_DAYS) {
                throw MonitorErrors.abnormalParamInvalid(
                        "days must be within " + MIN_DAYS + ".." + MAX_DAYS);
            }
            result = indexDailyQry.query(thscode, n);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", thscode);
        body.put("name", result.name());
        body.put("index_info", indexInfo(result.indexInfo()));
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (IndexDailyQryExe.Row r : result.rows()) {
            rows.add(KlineTspController.klineRowView(r.kline(), r.trend(), r.oscillator()));
        }
        body.put("rows", rows);
        body.put("source", "parquet:kline_index_daily");
        return body;
    }

    /**
     * 指数分钟线（M71 接线：东财 push2his kline klt=1 最新会话 live 直取）——
     * 契约键与未接线版逐键一致（symbol/name/date/rows/source），新增 pre_close
     * （昨收基准线）；date 参数=历史分钟（不在东财 klt=1 供给范围）→ 诚实空面
     * source=unavailable；网络失败/空数据同款降级，不 404 不造数（ADR-0003）。
     */
    @GetMapping("/minute")
    public Map<String, Object> minute(@RequestParam String symbol,
                                      @RequestParam(required = false) String date) {
        String thscode = normalizeSymbol(symbol);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", thscode);
        body.put("name", indexDailyQry.displayName(thscode).orElse(symbol));
        if (date != null && !date.isBlank()) {
            // 历史分钟未接线（东财 klt=1 只供最新会话，本地分钟分区另面）——
            // 200 空 rows 诚实空面，不 404 不造数
            body.put("date", date);
            body.put("rows", List.of());
            body.put("source", "unavailable");
            return body;
        }
        IndexMinuteQryExe.Session session = indexMinuteQry.latestSession(thscode);
        if (session == null || session.series().bars().isEmpty()) {
            body.put("date", null);
            body.put("rows", List.of());
            body.put("source", "unavailable");
            return body;
        }
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (EastmoneyClient.MinuteBar b : session.series().bars()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("datetime", b.datetime());
            row.put("open", b.open());
            row.put("close", b.close());
            row.put("high", b.high());
            row.put("low", b.low());
            row.put("volume", b.volume());
            row.put("amount", b.amount());
            rows.add(row);
        }
        body.put("date", session.series().date());
        // pre_close 双口径：优先源自带（东财 klt=1 实测不回 prePrice；腾讯 qt[4]
        // 有昨收）；缺失改取 parquet 指数日线里会话日前最后一个收盘——sync_daily
        // 产物恒可用；日线缺档 → null 如实（UI 不画基准线）
        Double preClose = session.series().preClose();
        if (preClose == null) {
            try {
                LocalDate sessionDate = LocalDate.parse(session.series().date());
                for (IndexDailyQryExe.Row r : indexDailyQry.query(thscode, 10).rows()) {
                    if (r.kline().date().isBefore(sessionDate)) {
                        preClose = r.kline().close();
                    }
                }
            } catch (Exception ignored) {
                // 日线解析失败不影响分时主面——pre_close 留 null 如实
            }
        }
        body.put("pre_close", preClose);
        body.put("rows", rows);
        body.put("source", session.source());
        return body;
    }

    /** 指数标的目录同步（SH/SZ/BJ × index，免费通道）；返回入库数。 */
    @PostMapping("/sync_instruments")
    public Map<String, Object> syncInstruments() {
        int count = indexDailySync.syncInstruments();
        Map<String, Object> body = new LinkedHashMap<>();
        // ok 键 = parity sweep 维护路由形状兼容（true 语义 = 端点应答成功；
        // count=0 = 目录为空/网络不可达的诚实空面，单所失败吞掉不抛）
        body.put("ok", true);
        body.put("status", "ok");
        body.put("count", count);
        return body;
    }

    /** 指数日K同步（instruments_index 全量，空表回退核心四只固定清单）。 */
    @PostMapping("/sync_daily")
    public Map<String, Object> syncDaily(@RequestParam(required = false) Integer days) {
        int n = days == null ? 365 : days;
        if (n < 30 || n > 5000) {
            throw MonitorErrors.abnormalParamInvalid("days must be within 30..5000");
        }
        int rows = indexDailySync.syncDaily(n);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("index_count", indexDailySync.instruments().size());
        body.put("rows_written", rows);
        return body;
    }

    /** index_info 投影（目录行；缺档 → 空 Map，不臆造）。 */
    private static Map<String, Object> indexInfo(ParquetInstrumentsRepository.InstrumentRow info) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (info != null) {
            out.put("symbol", info.symbol());
            out.put("name", info.name());
            out.put("code", info.code());
            out.put("exchange", info.exchange());
            out.put("asset_type", info.type());
        }
        return out;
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
}
