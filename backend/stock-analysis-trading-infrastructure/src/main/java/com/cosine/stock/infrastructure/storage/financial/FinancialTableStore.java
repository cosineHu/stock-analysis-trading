package com.cosine.stock.infrastructure.storage.financial;

import com.cosine.stock.infrastructure.config.DataProperties;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.io.LocalInputFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 财务表存储（票03；上游 services/financial_sync.py 的 FINANCIAL_TABLES 面：
 * metrics / income / balance_sheet / cash_flow / shares，目录
 * {@code {data}/financials/{table}/*.parquet}）。本仓无财务同步管道——目录
 * 恒空属常态（ReportsRegimeTspController 行数面同口径），读为空集不造数；
 * 表 schema 未知 → GenericRecord 全字段投影（容忍 schema 漂移）。
 */
@Component
public class FinancialTableStore {

    private static final Logger log = LoggerFactory.getLogger(FinancialTableStore.class);
    /** 上游 financial_sync.py:26 FINANCIAL_TABLES 逐字。 */
    public static final List<String> TABLES =
            List.of("metrics", "income", "balance_sheet", "cash_flow", "shares");

    private final Path financialsDir;

    public FinancialTableStore(DataProperties dataProperties) {
        this.financialsDir = Path.of(dataProperties.getDir(), "financials");
    }

    /** 指定标的的各表最新行（symbol 过滤 + period_end 倒序取 limit 期）。 */
    public Map<String, List<Map<String, Object>>> latestBySymbol(String symbol, int limitPerTable) {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        for (String table : TABLES) {
            out.put(table, latestRows(table, symbol, limitPerTable));
        }
        return out;
    }

    private List<Map<String, Object>> latestRows(String table, String symbol, int limit) {
        Path dir = financialsDir.resolve(table);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            List<Path> files = stream.filter(p -> p.getFileName().toString().endsWith(".parquet")).toList();
            for (Path file : files) {
                rows.addAll(readFile(file, symbol));
            }
        } catch (IOException e) {
            log.warn("financial table {} read failed: {}",
                    table, com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
            return List.of();
        }
        rows.sort(Comparator.comparing(
                (Map<String, Object> r) -> String.valueOf(r.getOrDefault("period_end", ""))).reversed());
        return rows.size() > limit ? new ArrayList<>(rows.subList(0, limit)) : rows;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readFile(Path file, String symbol) {
        List<Map<String, Object>> out = new ArrayList<>();
        try (var reader = AvroParquetReader.<GenericRecord>builder(new LocalInputFile(file)).build()) {
            GenericRecord record;
            while ((record = reader.read()) != null) {
                final GenericRecord row = record;
                Map<String, Object> mapped = new LinkedHashMap<>();
                row.getSchema().getFields().forEach(field -> {
                    Object value = row.get(field.name());
                    mapped.put(field.name(), value instanceof org.apache.avro.util.Utf8 utf8
                            ? utf8.toString() : value);
                });
                if (symbol.equals(String.valueOf(mapped.get("symbol")))) {
                    mapped.remove("symbol");
                    out.add(mapped);
                }
            }
        } catch (IOException e) {
            log.warn("financial parquet {} read failed: {}",
                    file, com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
        }
        return out;
    }
}
