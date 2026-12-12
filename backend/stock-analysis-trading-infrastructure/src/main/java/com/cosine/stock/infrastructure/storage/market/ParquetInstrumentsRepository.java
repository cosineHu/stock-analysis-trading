package com.cosine.stock.infrastructure.storage.market;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
 * TSP 兼容 instruments 名称面（dashboard 名称 enrich）。
 * 布局：{dataDir}/instruments/instruments.parquet——单文件、非分区，上游 polars 落盘
 * （symbol/name/code/exchange/region/type/listing_date 字符串 + 股本等可空 double +
 * as_of date32）。本地只读：名称由上游 instruments 管道维护；upsert 仅供测试夹具。
 * 文件静态少变 → 懒加载 + mtime 变化才重读；文件缺失 = 空名称面（调用方回退 symbol）。
 */
public class ParquetInstrumentsRepository {

    /**
     * 证券目录行（TSP instruments 全列投影）。
     *
     * <p>M132 起供选股初筛（{@code total_shares} → market_cap_min）；
     * M133 补齐其余六列——此前 {@link #upsert} 把它们一律写 null，
     * 于是「读进来 → 写回去」会静默丢掉整行的一半字段。上游 instruments
     * 六列均 **5558/5558** 有值。
     *
     * @param region      地区（上游恒 "CN"）
     * @param totalShares 总股本（market_cap_min 判定用）
     * @param floatShares 流通股本（上游有值；本仓暂无消费者，仍须保真 round-trip）
     * @param tickSize    最小变动价位（0.01）
     * @param limitUp     维表快照的涨停价（M148 翻面，上游 49d8df40b：as_of 与
     *                    交易日一致时是<b>盘中生效判定价的第一优先源</b>——交易所
     *                    权威值，见 {@code ScreenerLadderAssembler.effectiveLimitUp}；
     *                    as_of 过期或不匹配时回退会话参考价现算）
     * @param limitDown   维表快照的跌停价（本仓盘中无 down 侧消费面，round-trip 保真）
     * @param asOf        维表快照日期（{@code date32}；本地以 ISO 字符串承载）
     */
    public record InstrumentRow(
            String symbol,
            String name,
            String code,
            String exchange,
            String type,
            String listingDate,
            Double totalShares,
            String region,
            Double floatShares,
            Double tickSize,
            Double limitUp,
            Double limitDown,
            String asOf) {

        /** 七参形态（M132 形态；其余六列 null——测试夹具/最小构造）。 */
        public InstrumentRow(String symbol, String name, String code,
                             String exchange, String type, String listingDate,
                             Double totalShares) {
            this(symbol, name, code, exchange, type, listingDate, totalShares,
                    null, null, null, null, null, null);
        }

        /** 六参形态（totalShares 缺省 null——测试夹具/老维表行）。 */
        public InstrumentRow(String symbol, String name, String code,
                             String exchange, String type, String listingDate) {
            this(symbol, name, code, exchange, type, listingDate, null);
        }

        /** 既有五参形态（listing_date/totalShares 缺省 null——老股/未同步 维表行）。 */
        public InstrumentRow(String symbol, String name, String code,
                             String exchange, String type) {
            this(symbol, name, code, exchange, type, null, null);
        }
    }

    /** TSP instruments 契约 schema（与本仓读取的上游 polars 文件列同名同型）。 */
    static final Schema SCHEMA = new Schema.Parser().parse("""
            {"type":"record","name":"instruments","fields":[
              {"name":"symbol","type":"string"},
              {"name":"name","type":["null","string"],"default":null},
              {"name":"code","type":["null","string"],"default":null},
              {"name":"exchange","type":["null","string"],"default":null},
              {"name":"region","type":["null","string"],"default":null},
              {"name":"type","type":["null","string"],"default":null},
              {"name":"listing_date","type":["null","string"],"default":null},
              {"name":"total_shares","type":["null","double"],"default":null},
              {"name":"float_shares","type":["null","double"],"default":null},
              {"name":"tick_size","type":["null","double"],"default":null},
              {"name":"limit_up","type":["null","double"],"default":null},
              {"name":"limit_down","type":["null","double"],"default":null},
              {"name":"as_of","type":["null",{"type":"int","logicalType":"date"}],"default":null}
            ]}""");

    private final Path file;
    private final Object lock = new Object();
    private volatile long loadedMtime = Long.MIN_VALUE;
    private volatile Map<String, InstrumentRow> cached = Map.of();

    public ParquetInstrumentsRepository(String dataDir) {
        this(dataDir, "instruments");
    }

    /** 指数/ETF 等分表（instruments_index / instruments_etf）复用本仓单文件布局
     * （上游 index_sync「新版物理分开保存」同构，checkpoint §三十三）。 */
    public ParquetInstrumentsRepository(String dataDir, String subdirectory) {
        this.file = Paths.get(dataDir, subdirectory, "instruments.parquet");
    }

    /** 全量目录（symbol → 行）；文件缺失/读取失败 = 空（名称面属展示增强，不阻断）。 */
    public Map<String, InstrumentRow> all() {
        refreshIfNeeded();
        return cached;
    }

    /** 批量取名称（未命中回退调用方处理）；keepOrder=true 时按入参顺序输出。 */
    public Map<String, String> namesBySymbol(Collection<String> symbols) {
        Map<String, InstrumentRow> all = all();
        Map<String, String> out = new LinkedHashMap<>();
        for (String s : symbols) {
            InstrumentRow row = all.get(s);
            out.put(s, row == null || row.name() == null ? s : row.name());
        }
        return out;
    }

    public Optional<InstrumentRow> bySymbol(String symbol) {
        return Optional.ofNullable(all().get(symbol));
    }

    /** 测试夹具/未来同步工具用：整文件覆写。 */
    public void upsert(List<InstrumentRow> rows) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling("instruments.parquet." + System.nanoTime() + ".tmp");
            try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(
                            new LocalOutputFile(tmp))
                    .withSchema(SCHEMA)
                    .config("parquet.avro.write-old-list-structure", "false")
                    .build()) {
                for (InstrumentRow r : rows) {
                    GenericRecord rec = new GenericData.Record(SCHEMA);
                    rec.put("symbol", r.symbol());
                    rec.put("name", r.name());
                    rec.put("code", r.code());
                    rec.put("exchange", r.exchange());
                    rec.put("region", r.region());
                    rec.put("type", r.type());
                    rec.put("listing_date", r.listingDate());
                    rec.put("total_shares", r.totalShares());
                    rec.put("float_shares", r.floatShares());
                    rec.put("tick_size", r.tickSize());
                    rec.put("limit_up", r.limitUp());
                    rec.put("limit_down", r.limitDown());
                    rec.put("as_of", epochDay(r.asOf()));
                    writer.write(rec);
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            loadedMtime = Long.MIN_VALUE; // 强制下次重读
            refreshIfNeeded();
        } catch (IOException e) {
            throw new UncheckedIOException("instruments parquet write failed", e);
        }
    }

    private void refreshIfNeeded() {
        Path f = this.file;
        long mtime = Files.exists(f) ? mtimeOf(f) : Long.MIN_VALUE;
        if (mtime == loadedMtime) {
            return;
        }
        synchronized (lock) {
            mtime = Files.exists(f) ? mtimeOf(f) : Long.MIN_VALUE;
            if (mtime == loadedMtime) {
                return;
            }
            cached = mtime == Long.MIN_VALUE ? Map.of() : loadAll(f);
            loadedMtime = mtime;
        }
    }

    private long mtimeOf(Path f) {
        try {
            return Files.getLastModifiedTime(f).toMillis();
        } catch (IOException e) {
            return Long.MIN_VALUE;
        }
    }

    private Map<String, InstrumentRow> loadAll(Path f) {
        Map<String, InstrumentRow> out = new HashMap<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                new LocalInputFile(f)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                String symbol = str(rec, "symbol");
                if (symbol == null || symbol.isEmpty()) {
                    continue;
                }
                out.put(symbol, new InstrumentRow(
                        symbol,
                        str(rec, "name"),
                        str(rec, "code"),
                        str(rec, "exchange"),
                        str(rec, "type"),
                        str(rec, "listing_date"),
                        dbl(rec, "total_shares"),
                        str(rec, "region"),
                        dbl(rec, "float_shares"),
                        dbl(rec, "tick_size"),
                        dbl(rec, "limit_up"),
                        dbl(rec, "limit_down"),
                        dateStr(rec, "as_of")));
            }
        } catch (IOException e) {
            // 名称面属展示增强：损坏/半写文件不阻断业务，回退空（调用方用 symbol 兜底）
            return Map.of();
        }
        return Map.copyOf(out);
    }

    private static String str(GenericRecord rec, String field) {
        Object v = rec.get(field);
        return v == null ? null : String.valueOf(v);
    }

    /** 可空 double 列（null = 维表未披露，不补零）。 */
    private static Double dbl(GenericRecord rec, String field) {
        Object v = rec.get(field);
        return v instanceof Number n ? n.doubleValue() : null;
    }

    /**
     * date32 列 → ISO 字符串（null 保留 null）。上游 polars 落 date32，
     * avro 读回来可能是 {@link Integer}（epochDay）或 {@link LocalDate}——
     * 两种都接，避免因读取器差异把整列读成 null。
     */
    private static String dateStr(GenericRecord rec, String field) {
        Object v = rec.get(field);
        if (v == null) {
            return null;
        }
        if (v instanceof Integer epochDay) {
            return LocalDate.ofEpochDay(epochDay).toString();
        }
        if (v instanceof LocalDate date) {
            return date.toString();
        }
        return String.valueOf(v);
    }

    /** ISO 日期字符串 → date32 的 epochDay（null/不可解析 → null，不猜）。 */
    private static Integer epochDay(String iso) {
        if (iso == null || iso.isEmpty()) {
            return null;
        }
        try {
            return (int) LocalDate.parse(iso.substring(0, Math.min(10, iso.length()))).toEpochDay();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
