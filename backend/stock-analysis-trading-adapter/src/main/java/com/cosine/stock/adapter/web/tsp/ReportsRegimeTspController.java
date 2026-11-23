package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.executor.AiReportStore;
import com.cosine.stock.client.exception.ReportErrors;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.app.financial.FinancialSyncExe;
import com.cosine.stock.infrastructure.storage.financial.FinancialTableStore;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.io.LocalInputFile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 报告列表 + 财务状态 + 市场环境覆盖（parity 清扫，对照上游 api）。
 *
 * <p>三类 AI 报告存 data/user_data/ai_*.json（上游 JsonReportStore 布局，按
 * created_at 降序、上限裁剪）：market-recap→ai_market_recaps.json、
 * stock-analysis→ai_stock_reports.json、financials→ai_reports.json。
 * 报告列表/删除/保存为静态产物面；按需 AI 分析流（NDJSON）在
 * {@code AiAnalyzeTspController} 真做，本控制器不重复挂载同路径路由
 * （曾留过三个 AI-ANALYZE-501 旧拒面，2026-11-13 撤除，避免同路径双映射歧义）。
 * financials：扫 {dataDir}/financials/{table}/*.parquet 计行（本机目录为空 →
 * available=false 如实）。regime/coverage：market_indicators 真实行数/区间。
 */
@RestController
public class ReportsRegimeTspController {

    private final Path userDataDir;
    private final Path financialsDir;
    private final ParquetMarketIndicatorsRepository marketIndicators;
    private final AiReportStore reportStore;
    private final FinancialSyncExe financialSync;
    private final com.cosine.stock.app.user.executor.UserContextResolver users;

    public ReportsRegimeTspController(
            @Value("${app.data.dir}") String dataDir,
            ParquetMarketIndicatorsRepository marketIndicators,
            AiReportStore reportStore,
            FinancialSyncExe financialSync,
            com.cosine.stock.app.user.executor.UserContextResolver users) {
        this.userDataDir = Paths.get(dataDir, "user_data");
        this.financialsDir = Paths.get(dataDir, "financials");
        this.marketIndicators = marketIndicators;
        this.reportStore = reportStore;
        this.financialSync = financialSync;
        this.users = users;
    }

    /** GET 报告列表三端点：M78 owner 隔离——按当前读者过滤（存量无 owner 仅 admin 可见）。 */
    @GetMapping("/api/market-recap/reports")
    public Map<String, Object> recapReports() {
        return Map.of("reports", reportStore.list(AiReportStore.Kind.MARKET_RECAP, users.currentUsername()));
    }

    @GetMapping("/api/stock-analysis/reports")
    public Map<String, Object> stockReports() {
        return Map.of("reports", reportStore.list(AiReportStore.Kind.STOCK, users.currentUsername()));
    }

    @GetMapping("/api/financials/reports")
    public Map<String, Object> financialReports() {
        return Map.of("reports", reportStore.list(AiReportStore.Kind.FINANCIAL, users.currentUsername()));
    }

    /** GET /api/financials/status：表→行数/覆盖标的；last_sync=各表最新 parquet mtime。 */
    @GetMapping("/api/financials/status")
    public Map<String, Object> financialStatus() {
        Map<String, Object> tables = new LinkedHashMap<>();
        Map<String, Object> lastSync = new LinkedHashMap<>();
        long totalRows = 0;
        if (Files.isDirectory(financialsDir)) {
            try (var dirs = Files.list(financialsDir)) {
                for (Path table : dirs.filter(Files::isDirectory).toList()) {
                    long rows = 0;
                    long latest = 0;
                    Set<String> symbols = new HashSet<>();
                    try (var stream = Files.walk(table)) {
                        for (Path f : stream.filter(p -> p.getFileName().toString().endsWith(".parquet")).toList()) {
                            try {
                                try (var reader = AvroParquetReader
                                        .<GenericRecord>builder(
                                                new LocalInputFile(f))
                                        .build()) {
                                    GenericRecord rec;
                                    while ((rec = reader.read()) != null) {
                                        rows++;
                                        // symbols 口径 = 上游 df["symbol"].n_unique()（去重标的数）。
                                        // 本仓 store 是单 part.parquet 全标的布局——曾用「文件数」
                                        // 估计覆盖标的（分区布局的残留），5553 标的读成 1。
                                        Object sym = rec.get("symbol");
                                        if (sym != null) {
                                            symbols.add(String.valueOf(sym));
                                        }
                                    }
                                }
                                latest = Math.max(latest, Files.getLastModifiedTime(f).toMillis());
                            } catch (IOException ignored) {
                                // 单文件损坏不阻断状态面
                            }
                        }
                    } catch (IOException ignored) {
                        // 表目录不可读 → 计零
                    }
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("rows", rows);
                    t.put("symbols", symbols.size());
                    tables.put(table.getFileName().toString(), t);
                    if (latest > 0) {
                        lastSync.put(table.getFileName().toString(),
                                Instant.ofEpochMilli(latest).toString());
                    }
                    totalRows += rows;
                }
            } catch (IOException ignored) {
                // financials 目录缺失 → 全零
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("available", totalRows > 0);
        body.put("tables", tables);
        body.put("last_sync", lastSync);
        body.put("syncing", financialSync.isSyncing());
        return body;
    }

    /** GET /api/regime/coverage：market_indicators 真实覆盖（行数/最早/最新）。 */
    @GetMapping("/api/regime/coverage")
    public Map<String, Object> regimeCoverage() {
        List<ParquetMarketIndicatorsRepository.DatedIndicators> all =
                // M60（M52 同款口径）：读区间端点北京时间今日
                marketIndicators.readRange(LocalDate.of(2000, 1, 1), MarketSessions.cnToday());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rows", all.size());
        body.put("earliest_date", all.isEmpty() ? null : all.get(0).date().toString());
        body.put("latest_date", all.isEmpty() ? null : all.get(all.size() - 1).date().toString());
        return body;
    }

    /** POST /api/regime/mainline/recompute：主线轮动面未建（诚实 400，前端 catch 显示文案）。 */
    @PostMapping("/api/regime/mainline/recompute")
    public Map<String, Object> mainlineRecompute() {
        throw new BizException("REGIME-ML-001",
                "主线轮动重算依赖 concept/industry rank 面，本部署未接入");
    }

    // ── 财务数据面（上游 api/financials.py GET 系）─────────────────────────

    /**
     * GET /api/financials/{metrics|income|balance-sheet|cash-flow|shares}：读本地财务表。
     *
     * <p>上游 {@code get_financial_df} 就是 {@code data/financials/{table}/part.parquet}
     * 直读 + 可选 symbol 过滤，本仓布局一致，所以这是<b>真数据面</b>而不是占位。
     * 表不存在 → {@code {data: []}}（前端据此显示「无数据」，不是错误）。
     *
     * <p>URL 用连字符（{@code balance-sheet}），磁盘目录用下划线
     * （{@code balance_sheet}）——上游同一套映射。
     */
    @GetMapping("/api/financials/metrics")
    public Map<String, Object> financialMetrics(@RequestParam(required = false) String symbol) {
        return financialTable("metrics", symbol);
    }

    @GetMapping("/api/financials/income")
    public Map<String, Object> financialIncome(@RequestParam(required = false) String symbol) {
        return financialTable("income", symbol);
    }

    @GetMapping("/api/financials/balance-sheet")
    public Map<String, Object> financialBalanceSheet(@RequestParam(required = false) String symbol) {
        return financialTable("balance_sheet", symbol);
    }

    @GetMapping("/api/financials/cash-flow")
    public Map<String, Object> financialCashFlow(@RequestParam(required = false) String symbol) {
        return financialTable("cash_flow", symbol);
    }

    @GetMapping("/api/financials/shares")
    public Map<String, Object> financialShares(@RequestParam(required = false) String symbol) {
        return financialTable("shares", symbol);
    }

    /** 单表读取：{@code financials/{table}/part.parquet} → {data:[…]}。 */
    private Map<String, Object> financialTable(String table, String symbol) {
        Path part = financialsDir.resolve(table).resolve("part.parquet");
        List<Map<String, Object>> rows = new ArrayList<>();
        if (Files.isRegularFile(part)) {
            try (var reader = AvroParquetReader
                    .<GenericRecord>builder(
                            new LocalInputFile(part)).build()) {
                GenericRecord rec;
                while ((rec = reader.read()) != null) {
                    if (symbol != null && !symbol.isBlank()
                            && !symbol.equals(String.valueOf(rec.get("symbol")))) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (var field : rec.getSchema().getFields()) {
                        Object v = rec.get(field.name());
                        row.put(field.name(), avroValue(v));
                    }
                    rows.add(row);
                }
            } catch (IOException ignored) {
                // 单文件损坏 → 空表（不阻断页面）
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", rows);
        return body;
    }

    /** Avro 值是 Utf8/ByteBuffer 等包装类型，转成 Jackson 能正确序列化的形态。 */
    private static Object avroValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof CharSequence cs) {
            return cs.toString();
        }
        if (value instanceof ByteBuffer bb) {
            byte[] bytes = new byte[bb.remaining()];
            bb.duplicate().get(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return value;
    }

    /**
     * POST /api/financials/sync/{table}：触发财务表同步（FIN-501 真做）。
     *
     * <p>上游同语义：立即返回 {@code {status:"ok", synced:{started, reason?}}}，
     * 同步后台虚拟线程执行，前端轮询 GET /status 的 syncing 字段观察进度。
     * table ∈ metrics/income/balance_sheet/cash_flow/shares/all，其余 400（上游
     * HTTPException(400, invalid table) 同语义）。started=false + reason 为诚实
     * 降级（无 key/无标的/单飞冲突），前端据此提示而非傻等。
     */
    @PostMapping("/api/financials/sync/{table}")
    public Map<String, Object> financialSync(
            @PathVariable String table) {
        Set<String> valid = new HashSet<>(
                FinancialTableStore.TABLES);
        valid.add("all");
        if (!valid.contains(table)) {
            throw new BizException("BAD_SHAPE",
                    "invalid table: " + table + ", expected one of " + valid);
        }
        var result = financialSync.trigger("all".equals(table) ? null : table);
        Map<String, Object> synced = new LinkedHashMap<>();
        synced.put("started", result.started());
        if (result.reason() != null) {
            synced.put("reason", result.reason());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("synced", synced);
        return body;
    }

    // ── AI 报告 CRUD（三类报告共用 AiReportStore）──────────────────────────

    /** POST /api/financials/reports：保存一条财务分析报告。 */
    @PostMapping("/api/financials/reports")
    public Map<String, Object> saveFinancialReport(
            @RequestBody Map<String, Object> body) {
        return saved(AiReportStore.Kind.FINANCIAL, body);
    }

    /** DELETE /api/financials/reports/{id}：删除；不存在 → 404（前端静默处理）。 */
    @DeleteMapping("/api/financials/reports/{id}")
    public Map<String, Object> deleteFinancialReport(
            @PathVariable String id) {
        return deleted(AiReportStore.Kind.FINANCIAL, id);
    }

    /** POST /api/stock-analysis/reports：保存一条个股分析报告。 */
    @PostMapping("/api/stock-analysis/reports")
    public Map<String, Object> saveStockReport(
            @RequestBody Map<String, Object> body) {
        return saved(AiReportStore.Kind.STOCK, body);
    }

    /** DELETE /api/stock-analysis/reports/{id}。 */
    @DeleteMapping("/api/stock-analysis/reports/{id}")
    public Map<String, Object> deleteStockReport(
            @PathVariable String id) {
        return deleted(AiReportStore.Kind.STOCK, id);
    }

    /** POST /api/market-recap/reports：保存一条复盘报告。 */
    @PostMapping("/api/market-recap/reports")
    public Map<String, Object> saveRecapReport(
            @RequestBody Map<String, Object> body) {
        return saved(AiReportStore.Kind.MARKET_RECAP, body);
    }

    /** DELETE /api/market-recap/reports/{id}。 */
    @DeleteMapping("/api/market-recap/reports/{id}")
    public Map<String, Object> deleteRecapReport(
            @PathVariable String id) {
        return deleted(AiReportStore.Kind.MARKET_RECAP, id);
    }

    private Map<String, Object> saved(AiReportStore.Kind kind,
                                      Map<String, Object> body) {
        Map<String, Object> row = new java.util.LinkedHashMap<>(body == null ? Map.of() : body);
        // M78 owner 服务端权威注入（覆盖客户端伪造）；store 侧读写均按 owner 隔离
        row.put("owner", users.currentUsername());
        Map<String, Object> report = reportStore.save(kind, row);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("report", report);
        return out;
    }

    private Map<String, Object> deleted(AiReportStore.Kind kind,
                                        String id) {
        if (!reportStore.delete(kind, id, users.currentUsername())) {
            // 他人条目/不存在一律 REPORT-NF→404（不泄漏他人条目存在性，M78）
            throw ReportErrors.reportNotFound(id);
        }
        return Map.of("ok", true);
    }
}
