package com.cosine.stock.infrastructure.storage.financial;

import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.config.DataProperties;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.util.Utf8;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 财务表存储（票03；上游 services/financial_sync.py 的 FINANCIAL_TABLES 面：
 * metrics / income / balance_sheet / cash_flow / shares，目录
 * {@code {data}/financials/{table}/*.parquet}）。读为空集不造数（零事实原则）；
 * 表 schema 未知 → GenericRecord 全字段投影（容忍 schema 漂移）。
 *
 * <p>写面（FIN-501）：{@link #writeTable} 全量覆盖 part.parquet（上游
 * {@code _write_table} 同语义：非空才写，原子覆盖），动态 schema——列型按首扫
 * 推断（全数值→double，否则 string），上游 polars 逐列推断同思路。
 * {@link #mergeReportHistory} 直移上游 {@code _merge_report_history}：按
 * (symbol, period_end) 分组、各值列独立取 announce_date 最新非空值——「新行有值
 * 覆盖、缺列由旧行补齐」的覆盖/填空区分，多源并集共存。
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

    /** 全表读取（symbol 保留；上游 get_financial_df 直读面）。表缺失 → 空集。 */
    public List<Map<String, Object>> readTable(String table) {
        return latestRows(table, null, Integer.MAX_VALUE);
    }

    /** 表是否已有 (symbol, period_end) 键列（决定全量历史 vs 累积同步路径）。 */
    public boolean hasHistoryKeys(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            Object sym = row.get("symbol");
            Object pe = row.get("period_end");
            if (sym != null && !String.valueOf(sym).isBlank()
                    && pe != null && !String.valueOf(pe).isBlank()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 全量覆盖写 part.parquet（上游 _write_table 同语义：空集不写返回 0，
     * 非空原子覆盖）。列型按全量扫描推断：该列全部数值 → double，否则 string；
     * 稀疏列（仅个别行业有值）必须全量扫描，采样推断会静默丢列/错型（上游 #458 同修）。
     */
    public int writeTable(String table, List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return 0;
        }
        LinkedHashSet<String> columns = new LinkedHashSet<>();
        Set<String> numericColumns = new HashSet<>();
        Set<String> seenNonNumeric = new HashSet<>();
        for (Map<String, Object> row : rows) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getKey() == null) {
                    continue;
                }
                columns.add(e.getKey());
                Object v = e.getValue();
                if (v instanceof Number) {
                    numericColumns.add(e.getKey());
                } else if (v != null) {
                    seenNonNumeric.add(e.getKey());
                }
            }
        }
        numericColumns.removeAll(seenNonNumeric);

        List<String> ordered = new ArrayList<>(columns);
        Schema schema = buildSchema(ordered, numericColumns);
        Path dir = financialsDir.resolve(table);
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve("part.parquet." + System.nanoTime() + ".tmp");
            try (var writer = AvroParquetWriter.<GenericRecord>builder(new LocalOutputFile(tmp))
                    .withSchema(schema)
                    .config("parquet.avro.write-old-list-structure", "false")
                    .build()) {
                for (Map<String, Object> row : rows) {
                    GenericRecord rec = new GenericData.Record(schema);
                    for (String col : ordered) {
                        Object v = row.get(col);
                        if (v instanceof Number n) {
                            rec.put(col, n.doubleValue());
                        } else if (v instanceof CharSequence cs) {
                            rec.put(col, cs.toString());
                        } else {
                            rec.put(col, null);
                        }
                    }
                    writer.write(rec);
                }
            }
            Files.move(tmp, dir.resolve("part.parquet"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new IllegalStateException("financial table " + table + " write failed", e);
        }
        return rows.size();
    }

    /** 动态 Avro schema：数值列 union(null,double)、其余 union(null,string)。 */
    private Schema buildSchema(List<String> columns, Set<String> numericColumns) {
        List<Schema.Field> fields = new ArrayList<>();
        for (String col : columns) {
            Schema type = Schema.createUnion(List.of(Schema.create(Schema.Type.NULL),
                    Schema.create(numericColumns.contains(col)
                            ? Schema.Type.DOUBLE : Schema.Type.STRING)));
            fields.add(new Schema.Field(col, type, null, (Object) null));
        }
        return Schema.createRecord("financial_row", null, "com.cosine.stock.financial", false, fields);
    }

    /**
     * 上游 _merge_report_history 直移：按 (symbol, period_end) 分组，各值列独立取
     * announce_date 最新非空值——新同步行有值则覆盖，缺列由旧行补齐（多源并集共存）。
     * 无 announce_date 的行按输入顺序后写优先；公告日为空视为最旧，不得压过带公告日的行。
     */
    @SafeVarargs
    public static List<Map<String, Object>> mergeReportHistory(List<Map<String, Object>>... frames) {
        List<Map<String, Object>> valid = new ArrayList<>();
        LinkedHashSet<String> columns = new LinkedHashSet<>();
        for (List<Map<String, Object>> frame : frames) {
            if (frame == null) {
                continue;
            }
            for (Map<String, Object> row : frame) {
                Object sym = row.get("symbol");
                Object pe = row.get("period_end");
                if (sym == null || String.valueOf(sym).isBlank()
                        || pe == null || String.valueOf(pe).isBlank()) {
                    continue;
                }
                valid.add(row);
                columns.addAll(row.keySet());
            }
        }
        if (valid.isEmpty()) {
            return List.of();
        }
        List<String> valueColumns = columns.stream()
                .filter(c -> !"symbol".equals(c) && !"period_end".equals(c)).toList();
        // 公告日为空排最前（视为最旧）；同 (symbol, period_end) 内逐列取非空 last
        valid.sort(Comparator
                .comparing((Map<String, Object> r) -> String.valueOf(r.get("symbol")))
                .thenComparing(r -> String.valueOf(r.get("period_end")))
                .thenComparing(r -> String.valueOf(r.getOrDefault("announce_date", ""))));
        Map<String, Map<String, Object>> merged = new TreeMap<>();
        Map<String, Map<String, Boolean>> announced = new LinkedHashMap<>();
        for (Map<String, Object> row : valid) {
            String key = row.get("symbol") + "|" + row.get("period_end");
            Map<String, Object> out = merged.computeIfAbsent(key, k -> new LinkedHashMap<>());
            Map<String, Boolean> fromAnnounced = announced.computeIfAbsent(key, k -> new LinkedHashMap<>());
            out.put("symbol", row.get("symbol"));
            out.put("period_end", row.get("period_end"));
            boolean rowAnnounced = row.get("announce_date") != null
                    && !String.valueOf(row.get("announce_date")).isBlank();
            for (String col : valueColumns) {
                Object v = row.get(col);
                if (v == null) {
                    continue;
                }
                boolean currentFromAnnounced = Boolean.TRUE.equals(fromAnnounced.get(col));
                // 带公告日的行：越后（越新）越优先，覆盖一切；无公告日的行：只压过
                // 同样无公告日的旧行（后写优先），不得压过带公告日的值（上游排序语义）
                if (rowAnnounced || !currentFromAnnounced) {
                    out.put(col, v);
                    fromAnnounced.put(col, rowAnnounced);
                }
            }
        }
        return new ArrayList<>(merged.values());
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
                    table, SafeEcho.sanitize(e.toString()));
            return List.of();
        }
        rows.sort(Comparator.comparing(
                (Map<String, Object> r) -> String.valueOf(r.getOrDefault("period_end", ""))).reversed());
        return rows.size() > limit ? new ArrayList<>(rows.subList(0, limit)) : rows;
    }

    /** symbol 为 null → 全行保留（含 symbol 列，供同步管道读旧表）；否则过滤并剥 symbol。 */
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
                    mapped.put(field.name(), value instanceof Utf8 utf8
                            ? utf8.toString() : value);
                });
                if (symbol == null) {
                    out.add(mapped);
                } else if (symbol.equals(String.valueOf(mapped.get("symbol")))) {
                    mapped.remove("symbol");
                    out.add(mapped);
                }
            }
        } catch (IOException e) {
            log.warn("financial parquet {} read failed: {}",
                    file, SafeEcho.sanitize(e.toString()));
        }
        return out;
    }
}
