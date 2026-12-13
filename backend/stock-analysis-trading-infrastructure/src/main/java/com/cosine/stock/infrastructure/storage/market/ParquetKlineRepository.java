package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.market.KlineRow;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BinaryOperator;
import java.util.stream.Stream;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * TSP 兼容 Parquet 日K存储（票10）。
 * 布局：{dataDir}/kline_daily/date=YYYY-MM-DD/part.parquet，
 * 列：symbol(string), date(date32), open/high/low/close/volume/amount(double)
 * ——与 TSP polars 落盘完全同构（直读直写互证）。
 * 复权语义：本表存【未复权】原始 OHLCV（TickFlow adjust=none 与 fuyao dump
 * adjusted='none' 同口径）；前复权在读取侧按 adj_factor 推导（票14）。
 * 写入：按交易日分区 merge（按 symbol+date 去重）→ 临时文件 → 原子替换。
 * UPSERT 两种冲突策略：upsert（incoming 胜，TickFlow 增量路径）与
 * upsertKeepingExisting（存量胜，dump 批量快照路径——dump 无修订信息，
 * 不覆盖本地更新的行）。
 */
public class ParquetKlineRepository {

    /** TSP kline_daily 契约 schema（volume/amount 可空）。 */
    static final Schema SCHEMA = new Schema.Parser().parse("""
            {"type":"record","name":"kline_daily","fields":[
              {"name":"symbol","type":"string"},
              {"name":"date","type":{"type":"int","logicalType":"date"}},
              {"name":"open","type":"double"},
              {"name":"high","type":"double"},
              {"name":"low","type":"double"},
              {"name":"close","type":"double"},
              {"name":"volume","type":["null","double"],"default":null},
              {"name":"amount","type":["null","double"],"default":null}
            ]}""");

    /** 固定数量的 JVM 内写条带，避免按日期注册锁导致长生命周期内存增长；多进程写同一目录需单写者约束。 */
    private static final int PARTITION_LOCK_STRIPES = 64;
    private static final ReentrantLock[] PARTITION_LOCKS = java.util.stream.IntStream
            .range(0, PARTITION_LOCK_STRIPES)
            .mapToObj(ignored -> new ReentrantLock())
            .toArray(ReentrantLock[]::new);

    private final Path klineDir;

    public ParquetKlineRepository(String dataDir) {
        this(dataDir, "kline_daily");
    }

    /** 指数/ETF 等同构日K面（kline_index_daily / kline_etf_daily）复用本仓布局。 */
    public ParquetKlineRepository(String dataDir, String subdirectory) {
        this.klineDir = Paths.get(dataDir, subdirectory);
    }

    /** 追加/覆盖写入；按 (symbol,date) 去重，返回分区文件最终行数合计。 */
    public int upsert(List<KlineRow> rows) {
        return upsert(rows, (existing, incoming) -> incoming);
    }

    /**
     * keep-existing UPSERT（票13 dump 导入用）：(symbol,date) 冲突时保留本地已有行。
     * 策略依据：dump 是无修订信息的大批量快照，本地行若来自更及时的
     * TickFlow 增量（或更晚的 dump 轮次），不应被旧 dump 覆盖——
     * 「不覆盖更新的行」；新 (symbol,date) 键正常插入；重复导入幂等。
     */
    public int upsertKeepingExisting(List<KlineRow> rows) {
        return upsert(rows, (existing, incoming) -> existing);
    }

    /** 通用合并 UPSERT：conflict 决定同键时取已有行还是传入行。 */
    public int upsert(List<KlineRow> rows,
                      BinaryOperator<KlineRow> conflict) {
        Map<LocalDate, List<KlineRow>> byDate = new HashMap<>();
        for (KlineRow row : rows) {
            byDate.computeIfAbsent(row.date(), d -> new ArrayList<>()).add(row);
        }
        int written = 0;
        for (Map.Entry<LocalDate, List<KlineRow>> e : byDate.entrySet()) {
            written += upsertPartition(e.getKey(), e.getValue(), conflict);
        }
        return written;
    }

    /** 本地最新交易日（最新 date= 分区）；无数据时 null（冷启动判定用）。 */
    public LocalDate latestPartitionDate() {
        List<Path> partitions = listPartitionsDesc();
        return partitions.isEmpty() ? null : partitionDate(partitions.get(0));
    }

    /** 全部分区日期（新在前）——盘后质量校验用于定位上一分区（票15）。 */
    public List<LocalDate> partitionDatesDesc() {
        return listPartitionsDesc().stream().map(this::partitionDate).toList();
    }

    /** 读取指定分区的全量行（全部标的）——质量校验的缺失/异常检测输入（票15）。 */
    public List<KlineRow> readPartitionAll(LocalDate date) {
        Path partition = klineDir.resolve("date=" + date);
        return readPartition(partition, null);
    }

    /** 最近 days 个交易日的日K（按日期升序）。 */
    public List<KlineRow> readDaily(String thscode, int days) {
        return read(thscode, null, null, days);
    }

    /** [start,end] 闭区间的日K（按日期升序）。 */
    public List<KlineRow> readDaily(String thscode, LocalDate start, LocalDate end) {
        return read(thscode, start, end, Integer.MAX_VALUE);
    }

    /**
     * 批量读取指定标的的最近 raw close；按新到旧扫描分区，全部标的命中后停止。
     */
    public Map<String, Double> readLatestCloseBySymbol(Set<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> out = new HashMap<>();
        for (Path partition : listPartitionsDesc()) {
            for (KlineRow row : readPartition(partition, null)) {
                if (symbols.contains(row.symbol()) && !out.containsKey(row.symbol())
                        && Double.isFinite(row.close()) && row.close() > 0) {
                    out.put(row.symbol(), row.close());
                }
            }
            if (out.keySet().containsAll(symbols)) {
                break;
            }
        }
        return out;
    }

    /**
     * 批量读路径（enriched 全市场重算，issue enriched-scan-perf/01）：全部分区
     * 一次性读入按 symbol 分组，仅保留 thsCodes 内的标的（null = 不过滤）。
     * 替代逐标的 readDaily 的 O(标的×分区) 次文件打开（5558 只 × 246 分区），
     * 整库只开分区数次。分区按日期升序遍历，组内日期升序。
     */
    public Map<String, List<KlineRow>> readAllGroupedBySymbol(Set<String> thsCodes) {
        Map<String, List<KlineRow>> bySymbol = new HashMap<>();
        List<Path> partitions = listPartitionsDesc();
        for (int i = partitions.size() - 1; i >= 0; i--) {
            for (KlineRow row : readPartition(partitions.get(i), null)) {
                if (thsCodes != null && !thsCodes.contains(row.symbol())) {
                    continue;
                }
                bySymbol.computeIfAbsent(row.symbol(), k -> new ArrayList<>()).add(row);
            }
        }
        bySymbol.values().forEach(rows -> rows.sort(Comparator.comparing(KlineRow::date)));
        return bySymbol;
    }

    private List<KlineRow> read(String thscode, LocalDate start, LocalDate end, int days) {
        List<KlineRow> rows = new ArrayList<>();
        int partitionsRead = 0;
        for (Path partition : listPartitionsDesc()) {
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
        rows.sort(Comparator.comparing(KlineRow::date));
        return rows;
    }

    private int upsertPartition(LocalDate date, List<KlineRow> incoming,
                                BinaryOperator<KlineRow> conflict) {
        Path partition = klineDir.resolve("date=" + date).toAbsolutePath().normalize();
        ReentrantLock lock = partitionLock(partition);
        lock.lock();
        try {
            Path target = partition.resolve("part.parquet");
            Map<String, KlineRow> merged = new HashMap<>();
            if (Files.exists(target)) {
                readPartitionFile(target, null).forEach(r -> merged.put(r.symbol(), r));
            }
            incoming.forEach(r -> merged.merge(r.symbol(), r, conflict));
            try {
                Files.createDirectories(partition);
                Path tmp = partition.resolve("part.parquet." + System.nanoTime() + ".tmp");
                writeParquet(tmp, merged.values().stream()
                        .sorted(Comparator.comparing(KlineRow::symbol))
                        .toList());
                // 目标存在时先原子移动替换（ATOMIC_MOVE 语义即覆盖）
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return merged.size();
            } catch (IOException e) {
                throw new IllegalStateException("parquet upsert failed for partition " + date, e);
            }
        } finally {
            lock.unlock();
        }
    }

    private static ReentrantLock partitionLock(Path partition) {
        return PARTITION_LOCKS[Math.floorMod(partition.hashCode(), PARTITION_LOCK_STRIPES)];
    }

    private void writeParquet(Path file, List<KlineRow> rows) throws IOException {
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(
                        new LocalOutputFile(file))
                .withSchema(SCHEMA)
                .config("parquet.avro.write-old-list-structure", "false")
                .build()) {
            for (KlineRow r : rows) {
                GenericRecord rec = new GenericData.Record(SCHEMA);
                rec.put("symbol", r.symbol());
                rec.put("date", (int) r.date().toEpochDay());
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

    private List<KlineRow> readPartition(Path partition, String thscode) {
        Path file = partition.resolve("part.parquet");
        if (!Files.exists(file)) {
            return List.of();
        }
        return readPartitionFile(file, thscode);
    }

    private List<KlineRow> readPartitionFile(Path file, String thscode) {
        List<KlineRow> rows = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                new LocalInputFile(file)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                String symbol = String.valueOf(rec.get("symbol"));
                if (thscode != null && !symbol.equals(thscode)) {
                    continue;
                }
                Integer epochDay = (Integer) rec.get("date");
                Double volume = (Double) rec.get("volume");
                Double amount = (Double) rec.get("amount");
                rows.add(new KlineRow(
                        symbol,
                        LocalDate.ofEpochDay(epochDay),
                        (Double) rec.get("open"),
                        (Double) rec.get("high"),
                        (Double) rec.get("low"),
                        (Double) rec.get("close"),
                        volume == null ? null : volume,
                        amount == null ? null : amount));
            }
        } catch (IOException e) {
            throw new IllegalStateException("parquet read failed: " + file, e);
        }
        return rows;
    }

    /** date= 分区目录按日期倒序（最新在前）。 */
    private List<Path> listPartitionsDesc() {
        if (!Files.isDirectory(klineDir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(klineDir)) {
            return stream
                    .filter(p -> p.getFileName().toString().startsWith("date="))
                    .sorted(Comparator.comparing(this::partitionDate).reversed())
                    .toList();        } catch (IOException e) {
            throw new IllegalStateException("failed to list " + klineDir, e);
        }
    }

    private LocalDate partitionDate(Path partition) {
        String name = partition.getFileName().toString();
        return LocalDate.parse(name.substring("date=".length()));
    }

    /** 存储统计记录（数据页状态面板消费；partitions = date= 分区目录数）。 */
    public record KlineStorageStats(int partitions, int files, long rows, long bytes,
                                    int corrupted) {
    }

    /** 最新分区行数（footer 元数据，不读数据页；损坏/缺席 → null——调用方透 null
     * 前端容错，ParquetEnrichedRepository.latestPartitionRowCount 同款）。 */
    public Long latestPartitionRowCount() {
        List<Path> partitions = listPartitionsDesc();
        if (partitions.isEmpty()) {
            return null;
        }
        Path file = partitions.get(0).resolve("part.parquet");
        try (ParquetFileReader reader =
                     ParquetFileReader.open(new LocalInputFile(file))) {
            return reader.getRecordCount();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 存储统计（footer 元数据口径，O(分区数) 次 footer IO，不读数据页；损坏分区
     * 跳过计入 corrupted——ParquetEnrichedRepository.storageStats 同款实现，
     * checkpoint §四十：Data 页 etf_daily/index_daily 表位真值的数据源）。
     */
    public KlineStorageStats storageStats() {
        Logger log = LoggerFactory.getLogger(ParquetKlineRepository.class);
        long rows = 0L;
        long bytes = 0L;
        int files = 0;
        int corrupted = 0;
        List<Path> partitions = listPartitionsDesc();
        for (Path partition : partitions) {
            Path file = partition.resolve("part.parquet");
            if (!Files.exists(file)) {
                continue;
            }
            files++;
            try {
                bytes += Files.size(file);
                try (ParquetFileReader reader =
                             ParquetFileReader.open(new LocalInputFile(file))) {
                    rows += reader.getRecordCount();
                }
            } catch (IOException e) {
                corrupted++;   // 半写/损坏分区跳过，不拖垮状态面板
            }
        }
        if (corrupted > 0) {
            log.warn("kline storage stats skipped {} corrupt partition(s): rows={}, bytes={}",
                    corrupted, rows, bytes);
        }
        return new KlineStorageStats(partitions.size(), files, rows, bytes, corrupted);
    }
}
