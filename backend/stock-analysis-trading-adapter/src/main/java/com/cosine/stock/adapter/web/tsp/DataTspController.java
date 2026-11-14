package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.data.executor.DataStatusQryExe;
import com.cosine.stock.infrastructure.config.DataProperties;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.io.LocalInputFile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * TSP 兼容数据面状态端点（票 M2-09 点亮补缺，ADR-0006 原生 JSON）。
 * GET /api/data/status（api-contract §2.11 DataStatus）：Screener 页 as_of 的
 * 唯一来源（enriched.latest_date/earliest_date 驱动日期器与自动运行链）。
 * 聚合语义见 {@link DataStatusQryExe}（enriched 真实统计，其余表位 null）。
 *
 * <p>另补两个 2026-11-12 端点复核发现的面：{@code /api/data/schema/{table}}
 * 与 {@code /api/data/workload}。
 */
@RestController
public class DataTspController {

    /**
     * 上游 {@code _SCHEMA_VIEWS}：URL 段 → 本仓 parquet 目录名。
     *
     * <p>与上游同名同映射（连 {@code index_instruments} 这类边角都在）——表名对不上
     * 会让字段弹窗空着，而那看起来和「这表没数据」一模一样。
     */
    private static final Map<String, String> SCHEMA_VIEWS = Map.ofEntries(
            Map.entry("daily", "kline_daily"),
            Map.entry("enriched", "kline_enriched"),
            Map.entry("index_daily", "kline_index_daily"),
            Map.entry("index_enriched", "kline_index_enriched"),
            Map.entry("index_instruments", "instruments_index"),
            Map.entry("etf_daily", "kline_etf_daily"),
            Map.entry("etf_enriched", "kline_etf_enriched"),
            Map.entry("etf_instruments", "instruments_etf"),
            Map.entry("minute", "kline_minute"),
            Map.entry("adj_factor", "adj_factor"),
            Map.entry("instruments", "instruments"));

    /** 字段中文说明（未登记的列 desc 留空，不编造）。 */
    private static final Map<String, String> DAILY_DESC = Map.of(
            "symbol", "股票代码", "date", "交易日期", "open", "开盘价", "high", "最高价",
            "low", "最低价", "close", "收盘价", "volume", "成交量", "amount", "成交额");

    private static final Map<String, String> INDEX_DESC = Map.of(
            "symbol", "指数代码", "date", "交易日期", "open", "开盘点位", "high", "最高点位",
            "low", "最低点位", "close", "收盘点位", "volume", "成交量", "amount", "成交额");

    private static final Map<String, String> MINUTE_DESC = Map.of(
            "symbol", "股票代码", "ts_ms", "时间戳(毫秒)", "open", "开盘价", "high", "最高价",
            "low", "最低价", "close", "收盘价", "volume", "成交量", "amount", "成交额");

    private static final Map<String, String> INSTRUMENTS_DESC = Map.of(
            "symbol", "标的代码", "name", "名称", "code", "代码", "exchange", "交易所",
            "type", "类型", "listing_date", "上市日期");

    private final DataStatusQryExe statusQryExe;
    private final Path dataDir;

    public DataTspController(DataStatusQryExe statusQryExe,
                             DataProperties dataProperties) {
        this.statusQryExe = statusQryExe;
        this.dataDir = Paths.get(dataProperties.getDir());
    }

    /** GET /api/data/status：数据面各表统计（M2 仅 enriched 真实）。 */
    @GetMapping("/api/data/status")
    public Map<String, Object> status() {
        return statusQryExe.status();
    }

    /**
     * GET /api/data/schema/{table}：字段名/类型/中文说明（上游 {@code table_schema} 对偶）。
     *
     * <p><b>优先读真实 parquet 的 schema</b>（有数据时类型才是准的）；文件不存在则回退
     * 到静态字段定义（type 标 {@code —}）。两者都没有 → 空数组：未知表名不编造列。
     */
    @GetMapping("/api/data/schema/{table}")
    public List<Map<String, Object>> schema(@PathVariable String table) {
        String dirName = SCHEMA_VIEWS.get(table);
        if (dirName == null) {
            return List.of();
        }
        Map<String, String> desc = descFor(dirName);
        List<Map<String, Object>> fields = readParquetSchema(dirName, desc);
        if (!fields.isEmpty()) {
            return fields;
        }
        // 无数据：回静态定义（与上游 fallback 同口径）
        List<Map<String, Object>> fallback = new ArrayList<>();
        for (var e : desc.entrySet()) {
            Map<String, Object> field = new LinkedHashMap<>();
            field.put("name", e.getKey());
            field.put("type", "—");
            field.put("desc", e.getValue());
            fallback.add(field);
        }
        return fallback;
    }

    /**
     * GET /api/data/workload：进程级运行状态（上游 {@code workload.snapshot()} 对偶）。
     *
     * <p><b>本仓口径收窄</b>：上游那套是「按 group 统计请求/实际计算次数 + 各类作业
     * 限流器快照」。本仓没有那套计数埋点，只有 JVM 与线程的真实数字。所以这里只回
     * <b>确实存在</b>的量——{@code uptime_s}、堆内存、线程数；{@code groups} 恒空
     * （不是「都没跑」，是本仓不做分组计数）；{@code resources} 只填 JVM 指标。
     *
     * <p>前端此端点当前<b>无调用方</b>（DORMANT），收窄不影响任何页面；一旦有页面
     * 接入，它拿到的是真数据而不是编的计数器。
     */
    @GetMapping("/api/data/workload")
    public Map<String, Object> workload() {
        long uptimeMs = ManagementFactory.getRuntimeMXBean().getUptime();
        Runtime rt = Runtime.getRuntime();
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("heap_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        resources.put("heap_max_mb", rt.maxMemory() / (1024 * 1024));
        resources.put("threads", Thread.activeCount());
        resources.put("available_processors", rt.availableProcessors());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uptime_s", uptimeMs / 1000);
        body.put("groups", Map.of());
        body.put("resources", resources);
        return body;
    }

    private static Map<String, String> descFor(String dirName) {
        if (dirName.startsWith("kline_index")) {
            return INDEX_DESC;
        }
        if (dirName.startsWith("kline_etf") || dirName.startsWith("kline_daily")) {
            return DAILY_DESC;
        }
        if ("kline_minute".equals(dirName)) {
            return MINUTE_DESC;
        }
        if (dirName.startsWith("instruments")) {
            return INSTRUMENTS_DESC;
        }
        return Map.of();     // 未登记说明的表：列名照读，desc 留空
    }

    /** 读某表任一 parquet 分区的 schema；找不到文件 → 空。 */
    private List<Map<String, Object>> readParquetSchema(String dirName, Map<String, String> desc) {
        Path dir = dataDir.resolve(dirName);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        Path file;
        try (var stream = Files.walk(dir)) {
            file = stream.filter(p -> p.getFileName().toString().endsWith(".parquet"))
                    .findFirst().orElse(null);
        } catch (IOException e) {
            return List.of();
        }
        if (file == null) {
            return List.of();
        }
        try (var reader = AvroParquetReader
                .<GenericRecord>builder(
                        new LocalInputFile(file)).build()) {
            // 需要一条记录才能拿到 Avro schema；空文件读不出 → 走静态兜底
            GenericRecord rec = reader.read();
            if (rec == null) {
                return List.of();
            }
            List<Map<String, Object>> fields = new ArrayList<>();
            for (var field : rec.getSchema().getFields()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", field.name());
                item.put("type", avroTypeName(field.schema()));
                item.put("desc", desc.getOrDefault(field.name(), ""));
                fields.add(item);
            }
            return fields;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Avro schema 类型 → 展示用类型名（union 取第一个非 null 分支）。 */
    private static String avroTypeName(Schema schema) {
        if (schema.getType() == Schema.Type.UNION) {
            for (var branch : schema.getTypes()) {
                if (branch.getType() != Schema.Type.NULL) {
                    return avroTypeName(branch);
                }
            }
            return "null";
        }
        return schema.getType().getName();
    }
}
