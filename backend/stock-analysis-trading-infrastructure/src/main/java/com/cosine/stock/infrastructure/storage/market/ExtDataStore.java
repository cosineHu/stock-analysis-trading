package com.cosine.stock.infrastructure.storage.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 扩展数据面（概念/行业等用户维度表）——上游 app/services/ext_data.py 布局直读。
 *
 * <p>布局：{dataDir}/ext_data/{config_id}/config.json（表定义）+
 * part.parquet（snapshot 数据，与 config.json 同级）。config_id 白名单
 * {@code ^[a-zA-Z0-9_]+$}（防 ../ 穿越，与上游 _VALID_ID 一致）。
 * 列名保留中文原样（上游 polars 同构； Jackson Map 直通）。
 * 名称 enrich 由调用方接 {@link ParquetInstrumentsRepository}（对齐上游
 * _with_instrument_name：df 无 name 列才补）。
 */
public class ExtDataStore {

    /** config.json → 最小类型化投影（raw 保留原文档供契约透传）。 */
    public record ExtConfigData(
            String id,
            String label,
            String mode,
            String description,
            String pullUrl,
            JsonNode raw) {
    }

    public static final Pattern VALID_ID = Pattern.compile("^[a-zA-Z0-9_]+$");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path baseDir;

    public ExtDataStore(String dataDir) {
        this.baseDir = Paths.get(dataDir, "ext_data");
    }

    /** 全部配置（目录名升序）；目录缺失 = 空。 */
    public List<ExtConfigData> list() {
        if (!Files.isDirectory(baseDir)) {
            return List.of();
        }
        List<ExtConfigData> out = new ArrayList<>();
        try (var stream = Files.list(baseDir)) {
            for (Path dir : stream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList()) {
                Path cfg = dir.resolve("config.json");
                if (Files.isRegularFile(cfg)) {
                    readConfig(cfg).ifPresent(out::add);
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        return out;
    }

    public Optional<ExtConfigData> get(String configId) {
        if (configId == null || !VALID_ID.matcher(configId).matches()) {
            return Optional.empty();
        }
        return readConfig(baseDir.resolve(configId).resolve("config.json"));
    }

    /** snapshot 数据行（part.parquet 全量；缺失 = 空）。 */
    public List<Map<String, Object>> readSnapshotRows(String configId) {
        Path file = partFile(configId);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                new LocalInputFile(file)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (var field : rec.getSchema().getFields()) {
                    Object v = rec.get(field.name());
                    row.put(field.name(), v == null ? null : String.valueOf(v));
                }
                rows.add(row);
            }
        } catch (IOException e) {
            return List.of();
        }
        return rows;
    }

    /** snapshot 覆盖写（列序 = fields 顺序；值统一字符串化，null 保留）。返回行数。 */
    public int writeSnapshotRows(String configId, List<String> fieldOrder, List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder(
                "{\"type\":\"record\",\"name\":\"ext_snapshot\",\"fields\":[");
        for (int i = 0; i < fieldOrder.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":\"").append(fieldOrder.get(i)).append("\",\"type\":[\"null\",\"string\"],\"default\":null}");
        }
        sb.append("]}");
        Schema schema = new Schema.Parser().parse(sb.toString());

        Path dir = baseDir.resolve(configId);
        Path target = dir.resolve("part.parquet");
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve("part.parquet." + System.nanoTime() + ".tmp");
            try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(
                            new LocalOutputFile(tmp))
                    .withSchema(schema)
                    .config("parquet.avro.write-old-list-structure", "false")
                    .build()) {
                for (Map<String, Object> row : rows) {
                    GenericRecord rec = new GenericData.Record(schema);
                    for (String field : fieldOrder) {
                        Object v = row.get(field);
                        rec.put(field, v == null ? null : String.valueOf(v));
                    }
                    writer.write(rec);
                }
            }
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return rows.size();
        } catch (IOException e) {
            throw new UncheckedIOException("ext snapshot parquet write failed: " + configId, e);
        }
    }

    /** part.parquet mtime 的日期（ISO）；无文件 = null（对齐上游 latest_sync_date 语义）。 */
    public String latestSyncDate(String configId) {
        Path file = partFile(configId);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            long mtime = Files.getLastModifiedTime(file).toMillis();
            return LocalDate.ofInstant(Instant.ofEpochMilli(mtime), ZoneId.systemDefault()).toString();
        } catch (IOException e) {
            return null;
        }
    }

    private Path partFile(String configId) {
        if (configId == null || !VALID_ID.matcher(configId).matches()) {
            throw new IllegalArgumentException("非法 config_id: " + configId);
        }
        return baseDir.resolve(configId).resolve("part.parquet");
    }

    private Optional<ExtConfigData> readConfig(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            JsonNode n = JSON.readTree(Files.readString(file));
            String id = n.path("id").asText(null);
            if (id == null || id.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new ExtConfigData(
                    id,
                    n.path("label").asText(""),
                    n.path("mode").asText("snapshot"),
                    n.path("description").asText(""),
                    n.path("pull").path("url").asText(""),
                    n));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 写配置（整份覆盖）。调用方负责先校验 id 合法性与字段形状。
     *
     * <p>上游 {@code ExtConfigStore.upsert/create} 的对偶。原实现只有读路径，
     * 导致前端「新建扩展表」「编辑表定义」两个对话框点了没反应。
     * 原子写（temp + move），避免半截 config.json 让整张表消失。
     */
    public void writeConfig(String configId, Map<String, Object> config) {
        if (configId == null || !VALID_ID.matcher(configId).matches()) {
            throw new IllegalArgumentException("非法 config_id: " + configId);
        }
        Path dir = baseDir.resolve(configId);
        Path target = dir.resolve("config.json");
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve("config.json." + System.nanoTime() + ".tmp");
            Files.writeString(tmp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(config));
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("ext config write failed: " + configId, e);
        }
    }

    /** 删除配置目录（含数据）。返回是否真的删了（不存在 = false，调用方转 404）。 */
    public boolean deleteConfig(String configId) {
        if (configId == null || !VALID_ID.matcher(configId).matches()) {
            return false;
        }
        Path dir = baseDir.resolve(configId);
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException("ext config delete failed: " + configId, e);
        }
    }

    /** 原始配置文档（编辑对话框需完整回读，含 pull/created_at 等未类型化字段）。 */
    public Optional<JsonNode> rawConfig(String configId) {
        if (configId == null || !VALID_ID.matcher(configId).matches()) {
            return Optional.empty();
        }
        Path file = baseDir.resolve(configId).resolve("config.json");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readTree(Files.readString(file)));
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}
