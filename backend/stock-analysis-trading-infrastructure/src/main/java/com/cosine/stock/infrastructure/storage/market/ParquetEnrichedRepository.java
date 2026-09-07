package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.indicator.EnrichedRow;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * TSP 兼容 enriched 日K Parquet 存储（票 M2-04）。
 * 布局与 TSP kline_daily_enriched 完全同构（直读直写互证，真实 TSP 数据
 * 目录由 {@code ParquetEnrichedRepositoryTest} assumeTrue 直读验证）：
 * {dataDir}/kline_daily_enriched/date=YYYY-MM-DD/part.parquet，
 * 15 列 = TSP pipeline.ENRICHED_STORAGE_COLS 同序（票 M2-02 {@link EnrichedRow}）：
 * symbol/date + 前复权 OHLC + volume/amount 直通 + raw_close/raw_high/raw_low
 * + turnover_rate + consecutive_limit_ups/downs + quote_ts。
 * 复权语义：open/high/low/close 为前复权价，raw_* 为未复权原值——由写入侧
 * （EnrichedUpdateExe：停牌过滤 → 前复权 → 连板计数）保证，本类只管落盘/直读。
 * 写入：按交易日分区 merge（按 symbol+date 去重，incoming 胜，重算幂等）→
 * 临时文件 → 原子替换（ParquetKlineRepository 同模式）。
 */
public class ParquetEnrichedRepository {

    private static final Logger log = LoggerFactory.getLogger(ParquetEnrichedRepository.class);

    /** TSP kline_daily_enriched 契约 schema（ENRICHED_STORAGE_COLS 同序同型）。 */
    static final Schema SCHEMA = new Schema.Parser().parse("""
            {"type":"record","name":"kline_daily_enriched","fields":[
              {"name":"symbol","type":"string"},
              {"name":"date","type":{"type":"int","logicalType":"date"}},
              {"name":"open","type":"double"},
              {"name":"high","type":"double"},
              {"name":"low","type":"double"},
              {"name":"close","type":"double"},
              {"name":"volume","type":["null","double"],"default":null},
              {"name":"amount","type":["null","double"],"default":null},
              {"name":"raw_close","type":"double"},
              {"name":"raw_high","type":"double"},
              {"name":"raw_low","type":"double"},
              {"name":"turnover_rate","type":["null","double"],"default":null},
              {"name":"consecutive_limit_ups","type":"int"},
              {"name":"consecutive_limit_downs","type":"int"},
              {"name":"quote_ts","type":["null","long"],"default":null}
            ]}""");

    private final java.nio.file.Path enrichedDir;

    public ParquetEnrichedRepository(String dataDir) {
        this.enrichedDir = Paths.get(dataDir, "kline_daily_enriched");
    }

    /** 追加/覆盖写入；按 (symbol,date) 去重（incoming 胜），返回分区文件最终行数合计。 */
    public synchronized int upsert(List<EnrichedRow> rows) {
        Map<LocalDate, List<EnrichedRow>> byDate = new HashMap<>();
        for (EnrichedRow row : rows) {
            byDate.computeIfAbsent(row.date(), d -> new ArrayList<>()).add(row);
        }
        int written = 0;
        for (Map.Entry<LocalDate, List<EnrichedRow>> e : byDate.entrySet()) {
            written += upsertPartition(e.getKey(), e.getValue());
        }
        return written;
    }

    /** 本地最新交易日（最新 date= 分区）；无数据时 null。 */
    public LocalDate latestPartitionDate() {
        List<java.nio.file.Path> partitions = listPartitionsDesc();
        return partitions.isEmpty() ? null : partitionDate(partitions.get(0));
    }

    /** 全部分区日期（新在前）——端点 enriched 覆盖判定用（票 M2-04）。 */
    public List<LocalDate> partitionDatesDesc() {
        return listPartitionsDesc().stream().map(this::partitionDate).toList();
    }

    /** 读取指定分区的全量行（全部标的）。 */
    public List<EnrichedRow> readPartitionAll(LocalDate date) {
        java.nio.file.Path partition = enrichedDir.resolve("date=" + date);
        return readPartition(partition, null);
    }

    /** 最近 days 个交易日的 enriched 行（按日期升序）。 */
    public List<EnrichedRow> readDaily(String thscode, int days) {
        return read(thscode, null, null, days);
    }

    /** [start,end] 闭区间的 enriched 行（按日期升序）。 */
    public List<EnrichedRow> readDaily(String thscode, LocalDate start, LocalDate end) {
        return read(thscode, start, end, Integer.MAX_VALUE);
    }

    private List<EnrichedRow> read(String thscode, LocalDate start, LocalDate end, int days) {
        List<EnrichedRow> rows = new ArrayList<>();
        int partitionsRead = 0;
        for (java.nio.file.Path partition : listPartitionsDesc()) {
            LocalDate date = partitionDate(partition);
            if (start == null) {
                // days 模式：只扫最近 days 个分区（分区=交易日）
                if (partitionsRead >= days) {
                    break;
                }
                partitionsRead++;
            } else {
                if (date.isBefore(start)) {
                    continue;
                }
                if (date.isAfter(end)) {
                    continue;
                }
            }
            rows.addAll(readPartition(partition, thscode));
        }
        rows.sort(Comparator.comparing(EnrichedRow::date));
        return rows;
    }

    /** 分区 merge 去重（(symbol,date) 键 incoming 胜）→ 临时文件 → 原子替换。 */
    private int upsertPartition(LocalDate date, List<EnrichedRow> incoming) {
        java.nio.file.Path partition = enrichedDir.resolve("date=" + date);
        java.nio.file.Path target = partition.resolve("part.parquet");
        Map<String, EnrichedRow> merged = new HashMap<>();
        if (Files.exists(target)) {
            readPartitionFile(target, null).forEach(r -> merged.put(r.symbol(), r));
        }
        incoming.forEach(r -> merged.merge(r.symbol(), r, (existing, in) -> in));
        try {
            Files.createDirectories(partition);
            java.nio.file.Path tmp = partition.resolve("part.parquet." + System.nanoTime() + ".tmp");
            writeParquet(tmp, merged.values().stream()
                    .sorted(Comparator.comparing(EnrichedRow::symbol))
                    .toList());
            // 目标存在时先原子移动替换（ATOMIC_MOVE 语义即覆盖）
            try {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return merged.size();
        } catch (IOException e) {
            throw new IllegalStateException("parquet enriched upsert failed for partition " + date, e);
        }
    }

    private void writeParquet(java.nio.file.Path file, List<EnrichedRow> rows) throws IOException {
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(
                        new LocalOutputFile(file))
                .withSchema(SCHEMA)
                .config("parquet.avro.write-old-list-structure", "false")
                .build()) {
            for (EnrichedRow r : rows) {
                GenericRecord rec = new GenericData.Record(SCHEMA);
                rec.put("symbol", r.symbol());
                rec.put("date", (int) r.date().toEpochDay());
                rec.put("open", r.open());
                rec.put("high", r.high());
                rec.put("low", r.low());
                rec.put("close", r.close());
                rec.put("volume", r.volume());
                rec.put("amount", r.amount());
                rec.put("raw_close", r.rawClose());
                rec.put("raw_high", r.rawHigh());
                rec.put("raw_low", r.rawLow());
                rec.put("turnover_rate", r.turnoverRate());
                // TSP 列型 uint32：计数非负且有界，int 承载（读取侧 Number 取数）
                rec.put("consecutive_limit_ups", (int) r.consecutiveLimitUps());
                rec.put("consecutive_limit_downs", (int) r.consecutiveLimitDowns());
                rec.put("quote_ts", r.quoteTs());
                writer.write(rec);
            }
        }
    }

    private List<EnrichedRow> readPartition(java.nio.file.Path partition, String thscode) {
        java.nio.file.Path file = partition.resolve("part.parquet");
        if (!Files.exists(file)) {
            return List.of();
        }
        return readPartitionFile(file, thscode);
    }

    /** 泛型读（不投影）：avro schema 由 parquet 文件自推导——TSP polars 落盘
     * （large_string/uint32/int64）与本方 avro 落盘同一条读取路径。 */
    private List<EnrichedRow> readPartitionFile(java.nio.file.Path file, String thscode) {
        List<EnrichedRow> rows = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                new LocalInputFile(file)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                String symbol = String.valueOf(rec.get("symbol"));
                if (thscode != null && !symbol.equals(thscode)) {
                    continue;
                }
                Integer epochDay = (Integer) rec.get("date");
                Number up = (Number) rec.get("consecutive_limit_ups");
                Number down = (Number) rec.get("consecutive_limit_downs");
                rows.add(new EnrichedRow(
                        symbol,
                        LocalDate.ofEpochDay(epochDay),
                        (Double) rec.get("open"),
                        (Double) rec.get("high"),
                        (Double) rec.get("low"),
                        (Double) rec.get("close"),
                        (Double) rec.get("volume"),
                        (Double) rec.get("amount"),
                        (Double) rec.get("raw_close"),
                        (Double) rec.get("raw_high"),
                        (Double) rec.get("raw_low"),
                        (Double) rec.get("turnover_rate"),
                        up == null ? 0L : up.longValue(),
                        down == null ? 0L : down.longValue(),
                        (Long) rec.get("quote_ts")));
            }
        } catch (IOException e) {
            throw new IllegalStateException("parquet enriched read failed: " + file, e);
        }
        return rows;
    }

    /** date= 分区目录按日期倒序（最新在前）。 */
    private List<java.nio.file.Path> listPartitionsDesc() {
        if (!Files.isDirectory(enrichedDir)) {
            return List.of();
        }
        try (Stream<java.nio.file.Path> stream = Files.list(enrichedDir)) {
            return stream
                    .filter(p -> p.getFileName().toString().startsWith("date="))
                    .sorted(Comparator.comparing(this::partitionDate).reversed())
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("failed to list " + enrichedDir, e);
        }
    }

    private LocalDate partitionDate(java.nio.file.Path partition) {
        String name = partition.getFileName().toString();
        return LocalDate.parse(name.substring("date=".length()));
    }

    /**
     * 存储统计（票 M2-09）：分区数 + 全表行数 + 分区文件字节合计。行数走
     * Parquet footer 元数据（不读数据页，全表统计 O(分区数) 次 footer IO）；
     * enriched 目录整体缺席 → 全零（冷启动降级）。<b>损坏分区跳过不阻断</b>
     * （计入 corrupted——TSP polars 写分区非原子，管道并发写时 footer 读到
     * 半写文件是现实场景，状态面板不得因单分区裸 500，票07 损坏快照同语义；
     * corrupted > 0 时 WARN 留痕，行数少报可观测）。/api/data/status 消费。
     */
    public EnrichedStorageStats storageStats() {
        long rows = 0L;
        long bytes = 0L;
        int files = 0;
        int corrupted = 0;
        List<java.nio.file.Path> partitions = listPartitionsDesc();
        for (java.nio.file.Path partition : partitions) {
            java.nio.file.Path file = partition.resolve("part.parquet");
            if (!Files.exists(file)) {
                continue;
            }
            files++;
            try {
                bytes += Files.size(file);
                try (org.apache.parquet.hadoop.ParquetFileReader reader =
                             org.apache.parquet.hadoop.ParquetFileReader.open(new LocalInputFile(file))) {
                    rows += reader.getRecordCount();
                }
            } catch (IOException e) {
                corrupted++;   // 半写/损坏分区跳过，不拖垮状态面板
            }
        }
        if (corrupted > 0) {
            log.warn("enriched storage stats skipped {} corrupt partition(s): rows={}, bytes={}",
                    corrupted, rows, bytes);
        }
        return new EnrichedStorageStats(partitions.size(), files, rows, bytes, corrupted);
    }

    /** 最新分区的行数（footer 元数据，不读数据页；损坏/缺席 → null——
     * symbols_covered 的降级语义，调用方透 null 由前端容错）。 */
    public Long latestPartitionRowCount() {
        List<java.nio.file.Path> partitions = listPartitionsDesc();
        if (partitions.isEmpty()) {
            return null;
        }
        java.nio.file.Path file = partitions.get(0).resolve("part.parquet");
        try (org.apache.parquet.hadoop.ParquetFileReader reader =
                     org.apache.parquet.hadoop.ParquetFileReader.open(new LocalInputFile(file))) {
            return reader.getRecordCount();
        } catch (IOException e) {
            return null;
        }
    }

    /** {@link #storageStats()} 结果（partitions = date= 分区目录数；files = 含
     * part.parquet 的分区数；corrupted = footer 不可读被跳过的分区数）。 */
    public record EnrichedStorageStats(int partitions, int files, long rows, long bytes,
                                       int corrupted) {
    }
}
