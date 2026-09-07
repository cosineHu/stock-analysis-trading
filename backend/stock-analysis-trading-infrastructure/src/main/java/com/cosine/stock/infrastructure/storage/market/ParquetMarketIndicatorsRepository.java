package com.cosine.stock.infrastructure.storage.market;

import com.cosine.stock.domain.indicator.MarketIndicators;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.ParquetWriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 市场级派生指标 Parquet 存储（票 M2-05）。
 * 布局：{dataDir}/market_indicators/date=YYYY-MM-DD/part.parquet——hive 风格日期
 * 分区、每日<b>单行</b>（与 kline_daily_enriched 仓储同款布局约定；本组指标为
 * 本项目原创口径，无 TSP 布局互证义务）。18 列 = {@link MarketIndicators} 三族
 * + 活跃指数的扁平投影（比率/分数列可空，null = 数据缺失，读回不补零）。
 * 写入：同日重算单行覆盖（upsert 幂等，重跑即以最新权重覆盖）→ 临时文件 →
 * 原子替换（ParquetEnrichedRepository 同模式）。
 */
public class ParquetMarketIndicatorsRepository {

    /** market_indicators 契约 schema（单行/日；比率与分数列可空）。 */
    static final Schema SCHEMA = new Schema.Parser().parse("""
            {"type":"record","name":"market_indicators","fields":[
              {"name":"date","type":{"type":"int","logicalType":"date"}},
              {"name":"total_symbols","type":"int"},
              {"name":"above_ma5_count","type":"int"},
              {"name":"above_ma20_count","type":"int"},
              {"name":"above_ma60_count","type":"int"},
              {"name":"above_ma5_ratio","type":["null","double"],"default":null},
              {"name":"above_ma20_ratio","type":["null","double"],"default":null},
              {"name":"above_ma60_ratio","type":["null","double"],"default":null},
              {"name":"advancing_count","type":"int"},
              {"name":"change_known_count","type":"int"},
              {"name":"top10_pct_gain_share","type":["null","double"],"default":null},
              {"name":"top10_amount_share","type":["null","double"],"default":null},
              {"name":"trend_breadth_score","type":["null","double"],"default":null},
              {"name":"advance_participation_score","type":["null","double"],"default":null},
              {"name":"liquidity_score","type":["null","double"],"default":null},
              {"name":"speculation_score","type":["null","double"],"default":null},
              {"name":"temperature_score","type":["null","double"],"default":null},
              {"name":"active_market_index","type":["null","double"],"default":null}
            ]}""");

    /** 快照 = 交易日 + 指标值（读写两侧共用）。 */
    public record DatedIndicators(LocalDate date, MarketIndicators indicators) {
    }

    private final java.nio.file.Path rootDir;

    public ParquetMarketIndicatorsRepository(String dataDir) {
        this.rootDir = Paths.get(dataDir, "market_indicators");
    }

    /** 写入/覆盖指定交易日快照（同日重算幂等：incoming 胜）。 */
    public synchronized void upsert(LocalDate date, MarketIndicators indicators) {
        java.nio.file.Path partition = rootDir.resolve("date=" + date);
        java.nio.file.Path target = partition.resolve("part.parquet");
        try {
            Files.createDirectories(partition);
            java.nio.file.Path tmp = partition.resolve("part.parquet." + System.nanoTime() + ".tmp");
            writeParquet(tmp, date, indicators);
            try {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("parquet market indicators upsert failed for " + date, e);
        }
    }

    /**
     * 最新快照（as-of 语义）：≤ asOf 的最近分区；asOf null = 不设上限。
     */
    public synchronized Optional<DatedIndicators> readLatest(LocalDate asOf) {
        for (java.nio.file.Path partition : listPartitionsDesc()) {
            LocalDate date = partitionDate(partition);
            if (asOf != null && date.isAfter(asOf)) {
                continue;
            }
            List<DatedIndicators> rows = readPartition(partition);
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
        }
        return Optional.empty();
    }

    /** [start,end] 闭区间快照（升序；端点 null = 该侧不设界）。 */
    public synchronized List<DatedIndicators> readRange(LocalDate start, LocalDate end) {
        List<DatedIndicators> out = new ArrayList<>();
        for (java.nio.file.Path partition : listPartitionsDesc()) {
            LocalDate date = partitionDate(partition);
            if (start != null && date.isBefore(start)) {
                continue;
            }
            if (end != null && date.isAfter(end)) {
                continue;
            }
            out.addAll(readPartition(partition));
        }
        out.sort(Comparator.comparing(DatedIndicators::date));
        return out;
    }

    private void writeParquet(java.nio.file.Path file, LocalDate date, MarketIndicators m)
            throws IOException {
        MarketIndicators.Breadth b = m.breadth();
        MarketIndicators.Concentration c = m.concentration();
        MarketIndicators.Temperature t = m.temperature();
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(
                        new LocalOutputFile(file))
                .withSchema(SCHEMA)
                .config("parquet.avro.write-old-list-structure", "false")
                .build()) {
            GenericRecord rec = new GenericData.Record(SCHEMA);
            rec.put("date", (int) date.toEpochDay());
            rec.put("total_symbols", b.total());
            rec.put("above_ma5_count", b.aboveMa5Count());
            rec.put("above_ma20_count", b.aboveMa20Count());
            rec.put("above_ma60_count", b.aboveMa60Count());
            rec.put("above_ma5_ratio", b.aboveMa5Ratio());
            rec.put("above_ma20_ratio", b.aboveMa20Ratio());
            rec.put("above_ma60_ratio", b.aboveMa60Ratio());
            rec.put("advancing_count", b.advancingCount());
            rec.put("change_known_count", b.changeKnownCount());
            rec.put("top10_pct_gain_share", c.top10PctGainShare());
            rec.put("top10_amount_share", c.top10AmountShare());
            rec.put("trend_breadth_score", t.trendBreadthScore());
            rec.put("advance_participation_score", t.advanceParticipationScore());
            rec.put("liquidity_score", t.liquidityScore());
            rec.put("speculation_score", t.speculationScore());
            rec.put("temperature_score", t.score());
            rec.put("active_market_index", m.activeMarketIndex());
            writer.write(rec);
        }
    }

    /** 读取分区（每日单行；空/缺文件 → 空列表）。 */
    private List<DatedIndicators> readPartition(java.nio.file.Path partition) {
        java.nio.file.Path file = partition.resolve("part.parquet");
        if (!Files.exists(file)) {
            return List.of();
        }
        List<DatedIndicators> rows = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                new LocalInputFile(file)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                rows.add(new DatedIndicators(
                        LocalDate.ofEpochDay((Integer) rec.get("date")),
                        new MarketIndicators(
                                new MarketIndicators.Breadth(
                                        (Integer) rec.get("total_symbols"),
                                        (Integer) rec.get("above_ma5_count"),
                                        (Integer) rec.get("above_ma20_count"),
                                        (Integer) rec.get("above_ma60_count"),
                                        (Double) rec.get("above_ma5_ratio"),
                                        (Double) rec.get("above_ma20_ratio"),
                                        (Double) rec.get("above_ma60_ratio"),
                                        (Integer) rec.get("advancing_count"),
                                        (Integer) rec.get("change_known_count")),
                                new MarketIndicators.Concentration(
                                        (Double) rec.get("top10_pct_gain_share"),
                                        (Double) rec.get("top10_amount_share")),
                                new MarketIndicators.Temperature(
                                        (Double) rec.get("trend_breadth_score"),
                                        (Double) rec.get("advance_participation_score"),
                                        (Double) rec.get("liquidity_score"),
                                        (Double) rec.get("speculation_score"),
                                        (Double) rec.get("temperature_score")),
                                (Double) rec.get("active_market_index"))));
            }
        } catch (IOException e) {
            throw new IllegalStateException("parquet market indicators read failed: " + file, e);
        }
        return rows;
    }

    /** date= 分区目录按日期倒序（最新在前）。 */
    private List<java.nio.file.Path> listPartitionsDesc() {
        if (!Files.isDirectory(rootDir)) {
            return List.of();
        }
        try (Stream<java.nio.file.Path> stream = Files.list(rootDir)) {
            return stream
                    .filter(p -> p.getFileName().toString().startsWith("date="))
                    .sorted(Comparator.comparing(this::partitionDate).reversed())
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("failed to list " + rootDir, e);
        }
    }

    private LocalDate partitionDate(java.nio.file.Path partition) {
        String name = partition.getFileName().toString();
        return LocalDate.parse(name.substring("date=".length()));
    }
}
