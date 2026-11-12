package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 报告列表 + 财务状态 + 市场环境覆盖（parity 清扫，对照上游 api）。
 *
 * <p>三类 AI 报告存 data/user_data/ai_*.json（上游 JsonReportStore 布局，按
 * created_at 降序、上限裁剪）：market-recap→ai_market_recaps.json、
 * stock-analysis→ai_stock_reports.json、financials→ai_reports.json。
 * 本仓无 AI 报告生成面（M5 日报走 reports 域）→ 文件缺失=诚实空表。
 * financials：扫 {dataDir}/financials/{table}/*.parquet 计行（本机目录为空 →
 * available=false 如实）。regime/coverage：market_indicators 真实行数/区间。
 */
@RestController
public class ReportsRegimeTspController {

    private final Path userDataDir;
    private final Path financialsDir;
    private final ParquetMarketIndicatorsRepository marketIndicators;
    private final com.cosine.stock.app.ai.executor.AiReportStore reportStore;

    public ReportsRegimeTspController(
            @Value("${app.data.dir}") String dataDir,
            ParquetMarketIndicatorsRepository marketIndicators,
            com.cosine.stock.app.ai.executor.AiReportStore reportStore) {
        this.userDataDir = Paths.get(dataDir, "user_data");
        this.financialsDir = Paths.get(dataDir, "financials");
        this.marketIndicators = marketIndicators;
        this.reportStore = reportStore;
    }

    @GetMapping("/api/market-recap/reports")
    public Map<String, Object> recapReports() {
        return Map.of("reports", readStore("ai_market_recaps.json"));
    }

    @GetMapping("/api/stock-analysis/reports")
    public Map<String, Object> stockReports() {
        return Map.of("reports", readStore("ai_stock_reports.json"));
    }

    @GetMapping("/api/financials/reports")
    public Map<String, Object> financialReports() {
        return Map.of("reports", readStore("ai_reports.json"));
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
                    int files = 0;
                    long latest = 0;
                    try (var stream = Files.walk(table)) {
                        for (Path f : stream.filter(p -> p.getFileName().toString().endsWith(".parquet")).toList()) {
                            files++;
                            try {
                                try (var reader = org.apache.parquet.avro.AvroParquetReader
                                        .<org.apache.avro.generic.GenericRecord>builder(
                                                new org.apache.parquet.io.LocalInputFile(f))
                                        .build()) {
                                    while (reader.read() != null) {
                                        rows++;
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
                    int symbolsEstimate = files; // 无 symbol 列扫描的保守估计（空=0）
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("rows", rows);
                    t.put("symbols", symbolsEstimate);
                    tables.put(table.getFileName().toString(), t);
                    if (latest > 0) {
                        lastSync.put(table.getFileName().toString(),
                                java.time.Instant.ofEpochMilli(latest).toString());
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
        body.put("syncing", false);
        return body;
    }

    /** GET /api/regime/coverage：market_indicators 真实覆盖（行数/最早/最新）。 */
    @GetMapping("/api/regime/coverage")
    public Map<String, Object> regimeCoverage() {
        List<ParquetMarketIndicatorsRepository.DatedIndicators> all =
                marketIndicators.readRange(java.time.LocalDate.of(2000, 1, 1), java.time.LocalDate.now());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rows", all.size());
        body.put("earliest_date", all.isEmpty() ? null : all.get(0).date().toString());
        body.put("latest_date", all.isEmpty() ? null : all.get(all.size() - 1).date().toString());
        return body;
    }

    /** POST /api/regime/mainline/recompute：主线轮动面未建（诚实 400，前端 catch 显示文案）。 */
    @PostMapping("/api/regime/mainline/recompute")
    public Map<String, Object> mainlineRecompute() {
        throw new com.alibaba.cola.exception.BizException("REGIME-ML-001",
                "主线轮动重算依赖 concept/industry rank 面，本部署未接入");
    }

    /** JsonReportStore 布局读取（数组或 {reports:[...]} 兼容；created_at 降序）。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readStore(String filename) {
        Path file = userDataDir.resolve(filename);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            String json = Files.readString(file);
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            com.fasterxml.jackson.databind.JsonNode arr =
                    node.isArray() ? node : node.path("reports");
            if (!arr.isArray()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode item : arr) {
                out.add(new com.fasterxml.jackson.databind.ObjectMapper().convertValue(
                        item, Map.class));
            }
            out.sort((a, b) -> String.valueOf(b.getOrDefault("created_at", ""))
                    .compareTo(String.valueOf(a.getOrDefault("created_at", ""))));
            return out;
        } catch (IOException e) {
            return List.of();
        }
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
    public Map<String, Object> financialMetrics(@org.springframework.web.bind.annotation.RequestParam(required = false) String symbol) {
        return financialTable("metrics", symbol);
    }

    @GetMapping("/api/financials/income")
    public Map<String, Object> financialIncome(@org.springframework.web.bind.annotation.RequestParam(required = false) String symbol) {
        return financialTable("income", symbol);
    }

    @GetMapping("/api/financials/balance-sheet")
    public Map<String, Object> financialBalanceSheet(@org.springframework.web.bind.annotation.RequestParam(required = false) String symbol) {
        return financialTable("balance_sheet", symbol);
    }

    @GetMapping("/api/financials/cash-flow")
    public Map<String, Object> financialCashFlow(@org.springframework.web.bind.annotation.RequestParam(required = false) String symbol) {
        return financialTable("cash_flow", symbol);
    }

    @GetMapping("/api/financials/shares")
    public Map<String, Object> financialShares(@org.springframework.web.bind.annotation.RequestParam(required = false) String symbol) {
        return financialTable("shares", symbol);
    }

    /** 单表读取：{@code financials/{table}/part.parquet} → {data:[…]}。 */
    private Map<String, Object> financialTable(String table, String symbol) {
        Path part = financialsDir.resolve(table).resolve("part.parquet");
        List<Map<String, Object>> rows = new ArrayList<>();
        if (Files.isRegularFile(part)) {
            try (var reader = org.apache.parquet.avro.AvroParquetReader
                    .<org.apache.avro.generic.GenericRecord>builder(
                            new org.apache.parquet.io.LocalInputFile(part)).build()) {
                org.apache.avro.generic.GenericRecord rec;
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
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }
        return value;
    }

    /**
     * POST /api/financials/sync/{table}：触发财务表同步。
     *
     * <p>需要按表抓取财报数据的取数管道（上游 {@code financial_sync} + 独立调度器），
     * 本仓没有 → 如实拒绝。回 {@code started:true} 会让用户等一个永远不来的同步。
     */
    @PostMapping("/api/financials/sync/{table}")
    public Map<String, Object> financialSync(
            @org.springframework.web.bind.annotation.PathVariable String table) {
        throw new com.alibaba.cola.exception.BizException("FIN-501",
                "财务数据同步管道本部署未建（无 financial_sync 取数面与调度器）；"
                        + "现有表数据可读，缺失的表为空");
    }

    // ── AI 报告 CRUD（三类报告共用 AiReportStore）──────────────────────────

    /** POST /api/financials/reports：保存一条财务分析报告。 */
    @PostMapping("/api/financials/reports")
    public Map<String, Object> saveFinancialReport(
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
        return saved(com.cosine.stock.app.ai.executor.AiReportStore.Kind.FINANCIAL, body);
    }

    /** DELETE /api/financials/reports/{id}：删除；不存在 → 404（前端静默处理）。 */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/financials/reports/{id}")
    public Map<String, Object> deleteFinancialReport(
            @org.springframework.web.bind.annotation.PathVariable String id) {
        return deleted(com.cosine.stock.app.ai.executor.AiReportStore.Kind.FINANCIAL, id);
    }

    /** POST /api/stock-analysis/reports：保存一条个股分析报告。 */
    @PostMapping("/api/stock-analysis/reports")
    public Map<String, Object> saveStockReport(
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
        return saved(com.cosine.stock.app.ai.executor.AiReportStore.Kind.STOCK, body);
    }

    /** DELETE /api/stock-analysis/reports/{id}。 */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/stock-analysis/reports/{id}")
    public Map<String, Object> deleteStockReport(
            @org.springframework.web.bind.annotation.PathVariable String id) {
        return deleted(com.cosine.stock.app.ai.executor.AiReportStore.Kind.STOCK, id);
    }

    /** POST /api/market-recap/reports：保存一条复盘报告。 */
    @PostMapping("/api/market-recap/reports")
    public Map<String, Object> saveRecapReport(
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
        return saved(com.cosine.stock.app.ai.executor.AiReportStore.Kind.MARKET_RECAP, body);
    }

    /** DELETE /api/market-recap/reports/{id}。 */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/market-recap/reports/{id}")
    public Map<String, Object> deleteRecapReport(
            @org.springframework.web.bind.annotation.PathVariable String id) {
        return deleted(com.cosine.stock.app.ai.executor.AiReportStore.Kind.MARKET_RECAP, id);
    }

    /**
     * 三类 AI 分析流（financials/analyze、stock-analysis/analyze、market-recap/analyze）：
     * 需要「按标的/按日组织财务或行情上下文 + 专用提示词 + NDJSON 流式生成」。
     *
     * <p>本仓只有 M5 日报（reports 域，走固定模板与盘后调度），不是这套按需分析流。
     * 如实拒绝——回一条空流会让前端把对话框停在「正在分析…」。
     */
    @PostMapping("/api/financials/analyze")
    public Map<String, Object> burstFinancialAnalyze() {
        throw new com.alibaba.cola.exception.BizException("AI-ANALYZE-501",
                "按需财务 AI 分析流本部署未建；AI 助手（/api/custom/assistant/chat）可替代问答");
    }

    @PostMapping("/api/stock-analysis/analyze")
    public Map<String, Object> burstStockAnalyze() {
        throw new com.alibaba.cola.exception.BizException("AI-ANALYZE-501",
                "按需个股 AI 分析流本部署未建；AI 助手可替代问答");
    }

    @PostMapping("/api/market-recap/analyze")
    public Map<String, Object> burstRecapAnalyze() {
        throw new com.alibaba.cola.exception.BizException("AI-ANALYZE-501",
                "按需复盘 AI 分析流本部署未建；AI 助手可替代问答");
    }

    private Map<String, Object> saved(com.cosine.stock.app.ai.executor.AiReportStore.Kind kind,
                                      Map<String, Object> body) {
        Map<String, Object> report = reportStore.save(kind, body == null ? Map.of() : body);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("report", report);
        return out;
    }

    private Map<String, Object> deleted(com.cosine.stock.app.ai.executor.AiReportStore.Kind kind,
                                        String id) {
        if (!reportStore.delete(kind, id)) {
            throw new com.alibaba.cola.exception.BizException("REPORT-404", "报告不存在: " + id);
        }
        return Map.of("ok", true);
    }
}
