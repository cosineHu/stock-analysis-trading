package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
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
 * stock-analysis→ai_stock_reports.json、financials→ai_financial_reports.json。
 * 本仓无 AI 报告生成面（M5 日报走 reports 域）→ 文件缺失=诚实空表。
 * financials：扫 {dataDir}/financials/{table}/*.parquet 计行（本机目录为空 →
 * available=false 如实）。regime/coverage：market_indicators 真实行数/区间。
 */
@RestController
public class ReportsRegimeTspController {

    private final Path userDataDir;
    private final Path financialsDir;
    private final ParquetMarketIndicatorsRepository marketIndicators;

    public ReportsRegimeTspController(
            @Value("${app.data.dir}") String dataDir,
            ParquetMarketIndicatorsRepository marketIndicators) {
        this.userDataDir = Paths.get(dataDir, "user_data");
        this.financialsDir = Paths.get(dataDir, "financials");
        this.marketIndicators = marketIndicators;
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
        return Map.of("reports", readStore("ai_financial_reports.json"));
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
}
