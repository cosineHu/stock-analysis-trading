package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.MinuteKlineRow;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Stream;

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
 * TSP 兼容 Parquet 分钟K存储（票12）。
 * 布局：{dataDir}/kline_minute/date=YYYY-MM-DD/part.parquet（date=北京交易日），
 * 列：symbol(string), ts_ms(long, UTC 毫秒), open/high/low/close/volume/amount(double, 可空)。
 * 写入：按交易日分区 merge（按 symbol+ts_ms 去重）→ 临时文件 → 原子替换（同日K仓库模式）。
 */
public class ParquetMinuteKlineRepository {

    static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    static final Schema SCHEMA = new Schema.Parser().parse("""
            {"type":"record","name":"kline_minute","fields":[
              {"name":"symbol","type":"string"},
              {"name":"ts_ms","type":"long"},
              {"name":"open","type":["null","double"],"default":null},
              {"name":"high","type":"double"},
              {"name":"low","type":"double"},
              {"name":"close","type":"double"},
              {"name":"volume","type":["null","double"],"default":null},
              {"name":"amount","type":["null","double"],"default":null}
            ]}""");

    private final Path klineDir;

    public ParquetMinuteKlineRepository(String dataDir) {
        this(dataDir, "kline_minute");
    }

    /** 子目录变体（checkpoint §三十六：ETF 独立 kline_etf_minute 分区，上游同布局）。 */
    public ParquetMinuteKlineRepository(String dataDir, String subdirectory) {
        this.klineDir = Paths.get(dataDir, subdirectory);
    }

    /** 追加/覆盖写入；按 (symbol,ts_ms) 去重，返回分区文件最终行数合计。 */
    public int upsert(List<MinuteKlineRow> rows) {
        Map<LocalDate, List<MinuteKlineRow>> byDate = new HashMap<>();
        for (MinuteKlineRow row : rows) {
            byDate.computeIfAbsent(row.datetime().toLocalDate(), d -> new ArrayList<>()).add(row);
        }
        int written = 0;
        for (Map.Entry<LocalDate, List<MinuteKlineRow>> e : byDate.entrySet()) {
            written += upsertPartition(e.getKey(), e.getValue());
        }
        return written;
    }

    /** 某交易日全部标的的分钟K（板块等权分时聚合用；分区缺失 = 空集）。 */
    public List<MinuteKlineRow> readPartitionAll(LocalDate date) {
        Path file = klineDir.resolve("date=" + date).resolve("part.parquet");
        if (!Files.exists(file)) {
            return List.of();
        }
        return readPartitionFile(file, null);
    }

    /** 某交易日某标的的分钟K（按时间升序）。 */
    public List<MinuteKlineRow> readDay(String thscode, LocalDate date) {
        Path partition = klineDir.resolve("date=" + date);
        Path file = partition.resolve("part.parquet");
        if (!Files.exists(file)) {
            return List.of();
        }
        return readPartitionFile(file, thscode);
    }

    /** 全部分区日期（新在前）——GET /api/kline/minute-range 定位最近 N 个分时交易日（票19）。 */
    public List<LocalDate> partitionDatesDesc() {
        if (!Files.isDirectory(klineDir)) {
            return List.of();
        }
        try (Stream<Path> partitions = Files.list(klineDir)) {
            return partitions
                    .filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith("date="))
                    .map(name -> {
                        try {
                            return LocalDate.parse(name.substring("date=".length()));
                        } catch (RuntimeException e) {
                            return null;
                        }
                    })
                    .filter(d -> d != null)
                    .sorted(Comparator.reverseOrder())
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("minute partition list failed: " + klineDir, e);
        }
    }

    /** 最早分钟分区日期（回测 minute_fill 覆盖预检；无分区 = null）。 */
    public LocalDate earliestMinuteDate() {
        List<LocalDate> dates = partitionDatesDesc();
        return dates.isEmpty() ? null : dates.get(dates.size() - 1);
    }

    /** 存储统计记录（Data 页 storage 块消费；partitions = date= 分区目录数）。 */
    public record MinuteStorageStats(int partitions, int files, long bytes) {
    }

    /** 存储统计（§四十二 Data 页真值）：目录遍历 + 文件大小，不解 footer——
     * 分钟表量级大，上游 storage 块同口径只要文件数/字节数。 */
    public MinuteStorageStats storageStats() {
        if (!Files.isDirectory(klineDir)) {
            return new MinuteStorageStats(0, 0, 0L);
        }
        int partitions = 0;
        int files = 0;
        long bytes = 0L;
        try (Stream<Path> stream = Files.list(klineDir)) {
            for (Path partition : stream
                    .filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("date="))
                    .toList()) {
                partitions++;
                Path part = partition.resolve("part.parquet");
                if (Files.exists(part)) {
                    files++;
                    bytes += Files.size(part);
                }
            }
        } catch (IOException e) {
            return new MinuteStorageStats(partitions, files, bytes);
        }
        return new MinuteStorageStats(partitions, files, bytes);
    }

    /**
     * minute_fill 装载缝（BacktestJobExe 用）：按日期惰性索引分区 → (symbol → 行)。
     * 同一回测对同日多标的只读一次分区文件；日期无分区返回空表（诚实退日K口径）。
     */
    public Function<LocalDate,
            Map<String, List<MinuteKlineRow>>> partitionIndexer() {
        Map<LocalDate, Map<String, List<MinuteKlineRow>>> memo =
                new ConcurrentHashMap<>();
        return date -> memo.computeIfAbsent(date, d -> {
            Map<String, List<MinuteKlineRow>> bySymbol = new LinkedHashMap<>();
            for (MinuteKlineRow row : readPartitionAll(d)) {
                bySymbol.computeIfAbsent(row.symbol(), k -> new ArrayList<>()).add(row);
            }
            return bySymbol;
        });
    }

    private int upsertPartition(LocalDate date, List<MinuteKlineRow> incoming) {
        Path partition = klineDir.resolve("date=" + date);
        Path target = partition.resolve("part.parquet");
        Map<String, MinuteKlineRow> merged = new HashMap<>();
        if (Files.exists(target)) {
            readPartitionFile(target, null).forEach(r -> merged.put(key(r), r));
        }
        incoming.forEach(r -> merged.put(key(r), r));
        try {
            Files.createDirectories(partition);
            Path tmp = partition.resolve("part.parquet." + System.nanoTime() + ".tmp");
            writeParquet(tmp, merged.values().stream()
                    .sorted(Comparator.comparing(MinuteKlineRow::tsMs).thenComparing(MinuteKlineRow::symbol))
                    .toList());
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return merged.size();
        } catch (IOException e) {
            throw new IllegalStateException("parquet minute upsert failed for partition " + date, e);
        }
    }

    private static String key(MinuteKlineRow r) {
        return r.symbol() + "@" + r.tsMs();
    }

    private void writeParquet(Path file, List<MinuteKlineRow> rows) throws IOException {
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(
                        new LocalOutputFile(file))
                .withSchema(SCHEMA)
                .config("parquet.avro.write-old-list-structure", "false")
                .build()) {
            for (MinuteKlineRow r : rows) {
                GenericRecord rec = new GenericData.Record(SCHEMA);
                rec.put("symbol", r.symbol());
                rec.put("ts_ms", r.tsMs());
                rec.put("open", r.open());
                rec.put("high", r.high());
                rec.put("low", r.low());
                rec.put("close", r.close());
                rec.put("volume", r.volume());
                rec.put("amount", r.amount());
                writer.write(rec);
            }
        }
    }

    private List<MinuteKlineRow> readPartitionFile(Path file, String thscode) {
        List<MinuteKlineRow> rows = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                new LocalInputFile(file)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                String symbol = String.valueOf(rec.get("symbol"));
                if (thscode != null && !symbol.equals(thscode)) {
                    continue;
                }
                long tsMs = (Long) rec.get("ts_ms");
                LocalDateTime datetime = Instant.ofEpochMilli(tsMs).atZone(TRADE_ZONE).toLocalDateTime();
                rows.add(new MinuteKlineRow(
                        symbol,
                        datetime,
                        (Double) rec.get("open"),
                        (Double) rec.get("high"),
                        (Double) rec.get("low"),
                        (Double) rec.get("close"),
                        (Double) rec.get("volume"),
                        (Double) rec.get("amount")));
            }
        } catch (IOException e) {
            throw new IllegalStateException("parquet minute read failed: " + file, e);
        }
        rows.sort(Comparator.comparing(MinuteKlineRow::datetime));
        return rows;
    }
}
