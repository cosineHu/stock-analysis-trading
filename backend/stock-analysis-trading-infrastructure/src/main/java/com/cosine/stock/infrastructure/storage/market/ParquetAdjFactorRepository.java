package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;

/**
 * TSP 兼容复权因子 Parquet 存储（票14）。
 * 布局与 TSP kline_sync.sync_adj_factor 完全同构（直读直写互证）：
 * 单文件 {dataDir}/adj_factor/all.parquet，
 * 列：symbol(string), trade_date(date32), ex_factor(double，单事件比值非累积)。
 * 写入：与存量按 (symbol, trade_date) 去重（incoming 胜）→ 排序 → 原子替换。
 * ex_factor 累积链由读取侧构建（TSP pipeline._apply_adj_factor 同语义，见
 * {@link com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator}）。
 */
public class ParquetAdjFactorRepository {

    /** TSP adj_factor 契约 schema（ADJ_FACTOR_COLS = symbol/trade_date/ex_factor）。 */
    static final Schema SCHEMA = new Schema.Parser().parse("""
            {"type":"record","name":"adj_factor","fields":[
              {"name":"symbol","type":"string"},
              {"name":"trade_date","type":{"type":"int","logicalType":"date"}},
              {"name":"ex_factor","type":"double"}
            ]}""");

    private final Path allFile;

    public ParquetAdjFactorRepository(String dataDir) {
        this(dataDir, "adj_factor");
    }

    /** 子目录变体（checkpoint §三十五：ETF 独立 adj_factor_etf/all.parquet，上游同布局）。 */
    public ParquetAdjFactorRepository(String dataDir, String subdirectory) {
        this.allFile = Paths.get(dataDir, subdirectory, "all.parquet");
    }

    /** 合并写入（同键 incoming 胜）；返回文件最终行数。 */
    public synchronized int upsert(List<AdjustmentFactor> factors) {
        Map<String, AdjustmentFactor> merged = new TreeMap<>(
                Comparator.comparing((String k) -> k.substring(0, k.indexOf('|')))
                        .thenComparing(k -> LocalDate.parse(k.substring(k.indexOf('|') + 1))));
        readAll().forEach(f -> merged.put(key(f), f));
        factors.forEach(f -> merged.put(key(f), f));
        try {
            Files.createDirectories(allFile.getParent());
            Path tmp = allFile.resolveSibling("all.parquet." + System.nanoTime() + ".tmp");
            writeParquet(tmp, List.copyOf(merged.values()));
            try {
                Files.move(tmp, allFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, allFile, StandardCopyOption.REPLACE_EXISTING);
            }
            return merged.size();
        } catch (IOException e) {
            throw new IllegalStateException("adj_factor parquet upsert failed: " + allFile, e);
        }
    }

    /** 全量读取（按 symbol, trade_date 升序）；文件不存在时空表。 */
    public List<AdjustmentFactor> readAll() {
        if (!Files.exists(allFile)) {
            return List.of();
        }
        List<AdjustmentFactor> rows = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                new LocalInputFile(allFile)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                rows.add(toFactor(rec));
            }
        } catch (IOException e) {
            throw new IllegalStateException("adj_factor parquet read failed: " + allFile, e);
        }
        return rows;
    }

    /** 单标的全量因子（升序）。 */
    public List<AdjustmentFactor> read(String symbol) {
        return readAll().stream().filter(f -> f.symbol().equals(symbol)).toList();
    }

    /**
     * 全量按 symbol 分组（组内 trade_date 升序）——enriched 全市场重算的批量读
     * 路径（issue enriched-scan-perf/01）：单文件一次打开替代逐标的 read 的
     * O(标的) 次全量读。readAll 文件序即 (symbol, trade_date) 升序，组内天然有序。
     */
    public Map<String, List<AdjustmentFactor>> readAllGroupedBySymbol() {
        Map<String, List<AdjustmentFactor>> bySymbol = new LinkedHashMap<>();
        for (AdjustmentFactor f : readAll()) {
            bySymbol.computeIfAbsent(f.symbol(), k -> new ArrayList<>()).add(f);
        }
        return bySymbol;
    }

    private static AdjustmentFactor toFactor(GenericRecord rec) {
        return new AdjustmentFactor(
                String.valueOf(rec.get("symbol")),
                LocalDate.ofEpochDay((Integer) rec.get("trade_date")),
                (Double) rec.get("ex_factor"));
    }

    private void writeParquet(Path file, List<AdjustmentFactor> factors) throws IOException {
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(
                new LocalOutputFile(file))
                .withSchema(SCHEMA)
                .config("parquet.avro.write-old-list-structure", "false")
                .build()) {
            for (AdjustmentFactor f : factors) {
                GenericRecord rec = new GenericData.Record(SCHEMA);
                rec.put("symbol", f.symbol());
                rec.put("trade_date", (int) f.tradeDate().toEpochDay());
                rec.put("ex_factor", f.exFactor());
                writer.write(rec);
            }
        }
    }

    private static String key(AdjustmentFactor f) {
        return f.symbol() + "|" + f.tradeDate();
    }

    /** all.parquet 字节数（§四十二 Data 页 storage 块；缺席/不可读 = 0）。 */
    public long fileBytes() {
        try {
            return java.nio.file.Files.exists(allFile) ? java.nio.file.Files.size(allFile) : 0L;
        } catch (java.io.IOException e) {
            return 0L;
        }
    }
}
