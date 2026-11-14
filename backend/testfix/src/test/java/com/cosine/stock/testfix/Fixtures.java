package com.cosine.stock.testfix;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.io.LocalInputFile;

/**
 * testfix fixtures 装载（票01）：fixtures/ 随模块入库，classpath 定位根目录。
 *
 * <p>布局（scripts/testfix/generate-fixtures.py 产出）：
 * <pre>
 * fixtures/seed/kline_daily/date=YYYY-MM-DD/part.parquet    原始日K（未复权，8 列）
 * fixtures/seed/adj_factor/all.parquet                       复权因子（种子标的全历史）
 * fixtures/seed/instruments/instruments.parquet              名称/涨跌停价（ST 标记来源）
 * fixtures/expected/kline_daily_enriched/date=YYYY-MM-DD/…   TSP compute_enriched 落盘 15 列
 * </pre>
 *
 * <p>seed kline/adj_factor 复用 M1 infrastructure 读取器（直读直写互证的同一条代码路径）；
 * enriched/instruments 含 uint32/int64/nullable 列，走 parquet-avro 的 generic 读取
 * （avro schema 由 parquet 文件 schema 推导，值经 Number 取数，避免投影兼容矩阵）。
 */
final class Fixtures {

    /** TSP kline_daily_enriched 落盘 15 列（pipeline.ENRICHED_STORAGE_COLS 同序）。 */
    static final List<String> ENRICHED_BASELINE_COLUMNS = List.of(
            "symbol", "date", "open", "high", "low", "close", "volume", "amount",
            "raw_close", "raw_high", "raw_low", "turnover_rate",
            "consecutive_limit_ups", "consecutive_limit_downs", "quote_ts");

    /** enriched 15 列中由数值承载的列（键列 symbol/date 之外）。 */
    static final List<String> ENRICHED_VALUE_COLUMNS = ENRICHED_BASELINE_COLUMNS.subList(2, 15);

    /**
     * 计算态指标期望列（票02 趋势/基础族）：vendored compute_enriched 真跑产出
     * （expected/indicators/part.parquet，冷启动口径——窗口头部 null 是 golden 一部分）。
     */
    static final List<String> INDICATOR_COLUMNS = List.of(
            "symbol", "date", "ma5", "ma10", "ma20", "ma30", "ma60",
            "vol_ma5", "vol_ratio_5d", "change_pct");

    /**
     * 计算态指标期望列（票03 振荡/波动族；同一 expected/indicators/part.parquet）。
     * TSP 实际列名：rsi_6/rsi_14/rsi_24（<b>无 rsi_12</b>）、boll_upper/boll_lower
     * （<b>无 boll_mid</b>——mid 即 ma20）；口径以 pipeline.py 为准。
     */
    static final List<String> OSCILLATOR_VOLATILITY_COLUMNS = List.of(
            "symbol", "date", "macd_dif", "macd_dea", "macd_hist",
            "rsi_6", "rsi_14", "rsi_24",
            "boll_upper", "boll_lower",
            "kdj_k", "kdj_d", "kdj_j",
            "atr_14");

    /**
     * 计算态指标期望列（票 M4-04 派生族；同一 expected/indicators/part.parquet）。
     * 口径要点（TSP pipeline.compute_indicators 为准）：momentum_Nd 分母 =
     * close.shift(N)；emaN 种子 = 首个 close（adjust=False）；annual_vol_20d =
     * 日简单收益 rolling_std(20, ddof=1) × √252（首行 null 污染 → 首个非 null
     * 在第 21 行）；amplitude 分母 = prev_close（≤0/null → null）；high_60d/low_60d
     * = <b>close</b>（非 high/low 价）60 日滚动极值（含当日）。
     */
    static final List<String> DERIVED_INDICATOR_COLUMNS = List.of(
            "symbol", "date",
            "momentum_5d", "momentum_10d", "momentum_20d", "momentum_30d", "momentum_60d",
            "ema5", "ema10", "ema20", "ema30", "ema60",
            "annual_vol_20d", "amplitude", "prev_close",
            "vol_ma10", "high_60d", "low_60d");

    private static Path cachedRoot;

    private Fixtures() {
    }

    /** fixtures 根目录（classpath 资源 → 路径）。 */
    static Path root() {
        if (cachedRoot == null) {
            URL url = Fixtures.class.getClassLoader().getResource("fixtures/manifest.json");
            if (url == null) {
                throw new IllegalStateException("classpath 上找不到 fixtures/manifest.json"
                        + "（fixtures 未入库或资源未拷贝）");
            }
            try {
                cachedRoot = Paths.get(url.toURI()).getParent();
            } catch (URISyntaxException e) {
                throw new IllegalStateException("invalid fixtures resource url: " + url, e);
            }
        }
        return cachedRoot;
    }

    /** seed 原始日K（全部种子标的，按 symbol/date 升序）——M1 读取器直读 TSP 布局。 */
    static List<KlineRow> seedKline() {
        ParquetKlineRepository repo = new ParquetKlineRepository(
                root().resolve("seed").toString());
        List<KlineRow> rows = new ArrayList<>();
        for (LocalDate date : repo.partitionDatesDesc()) {
            rows.addAll(repo.readPartitionAll(date));
        }
        rows.sort(Comparator.comparing(KlineRow::date).thenComparing(KlineRow::symbol));
        return rows;
    }

    /** seed 复权因子（全历史，升序）。 */
    static List<AdjustmentFactor> adjFactors() {
        return new ParquetAdjFactorRepository(root().resolve("seed").toString()).readAll();
    }

    /** seed instruments 名称表（ST 风险警示标记来源；TSP 以当前名称回溯全历史——同口径）。 */
    static Map<String, String> instrumentNames() {
        Path file = root().resolve("seed/instruments/instruments.parquet");
        Map<String, String> names = new HashMap<>();
        for (GenericRecord rec : readAll(file)) {
            names.put(String.valueOf(rec.get("symbol")),
                    rec.get("name") == null ? null : String.valueOf(rec.get("name")));
        }
        return names;
    }

    /** 期望 enriched 全量 15 列 golden 表。 */
    static GoldenTable enrichedExpected() {
        GoldenTable.Builder builder = GoldenTable.builder(ENRICHED_BASELINE_COLUMNS);
        Path base = root().resolve("expected/kline_daily_enriched");
        try (Stream<Path> partitions = Files.list(base)) {
            partitions.filter(p -> p.getFileName().toString().startsWith("date="))
                    .sorted()
                    .forEach(p -> readEnrichedPartition(p.resolve("part.parquet"), builder));
        } catch (IOException e) {
            throw new UncheckedIOException("failed to list " + base, e);
        }
        return builder.build();
    }

    /** 期望计算态指标 golden 表（票02 趋势/基础族，expected/indicators/part.parquet）。 */
    static GoldenTable expectedIndicators() {
        Path file = root().resolve("expected/indicators/part.parquet");
        GoldenTable.Builder builder = GoldenTable.builder(INDICATOR_COLUMNS);
        for (GenericRecord rec : readAll(file)) {
            String symbol = String.valueOf(rec.get("symbol"));
            LocalDate date = LocalDate.ofEpochDay(((Number) rec.get("date")).longValue());
            builder.row(key(symbol, date), symbol, date,
                    rec.get("ma5"), rec.get("ma10"), rec.get("ma20"), rec.get("ma30"),
                    rec.get("ma60"), rec.get("vol_ma5"), rec.get("vol_ratio_5d"),
                    rec.get("change_pct"));
        }
        return builder.build();
    }

    /** 期望计算态指标 golden 表（票03 振荡/波动族，同一 parquet 的新增列）。 */
    static GoldenTable expectedOscillatorIndicators() {
        Path file = root().resolve("expected/indicators/part.parquet");
        GoldenTable.Builder builder = GoldenTable.builder(OSCILLATOR_VOLATILITY_COLUMNS);
        for (GenericRecord rec : readAll(file)) {
            String symbol = String.valueOf(rec.get("symbol"));
            LocalDate date = LocalDate.ofEpochDay(((Number) rec.get("date")).longValue());
            builder.row(key(symbol, date), symbol, date,
                    rec.get("macd_dif"), rec.get("macd_dea"), rec.get("macd_hist"),
                    rec.get("rsi_6"), rec.get("rsi_14"), rec.get("rsi_24"),
                    rec.get("boll_upper"), rec.get("boll_lower"),
                    rec.get("kdj_k"), rec.get("kdj_d"),
                    rec.get("kdj_j"), rec.get("atr_14"));
        }
        return builder.build();
    }

    /** 期望计算态指标 golden 表（票 M4-04 派生族，同一 parquet 的新增列）。 */
    static GoldenTable expectedDerivedIndicators() {
        Path file = root().resolve("expected/indicators/part.parquet");
        GoldenTable.Builder builder = GoldenTable.builder(DERIVED_INDICATOR_COLUMNS);
        for (GenericRecord rec : readAll(file)) {
            String symbol = String.valueOf(rec.get("symbol"));
            LocalDate date = LocalDate.ofEpochDay(((Number) rec.get("date")).longValue());
            builder.row(key(symbol, date), symbol, date,
                    rec.get("momentum_5d"), rec.get("momentum_10d"),
                    rec.get("momentum_20d"), rec.get("momentum_30d"),
                    rec.get("momentum_60d"),
                    rec.get("ema5"), rec.get("ema10"), rec.get("ema20"),
                    rec.get("ema30"), rec.get("ema60"),
                    rec.get("annual_vol_20d"), rec.get("amplitude"),
                    rec.get("prev_close"), rec.get("vol_ma10"),
                    rec.get("high_60d"), rec.get("low_60d"));
        }
        return builder.build();
    }

    private static void readEnrichedPartition(Path file, GoldenTable.Builder builder) {
        for (GenericRecord rec : readAll(file)) {
            String symbol = String.valueOf(rec.get("symbol"));
            LocalDate date = LocalDate.ofEpochDay(((Number) rec.get("date")).longValue());
            Object[] values = new Object[ENRICHED_BASELINE_COLUMNS.size()];
            values[0] = symbol;
            values[1] = date;
            for (int i = 0; i < ENRICHED_VALUE_COLUMNS.size(); i++) {
                values[i + 2] = rec.get(ENRICHED_VALUE_COLUMNS.get(i));
            }
            builder.row(key(symbol, date), values);
        }
    }

    /**
     * 票06 期望策略信号（expected/strategies/part.parquet，vendored matrix_native
     * 策略真跑产出）：strategy_id → channel("entry"/"exit") → "symbol|YYYY-MM-DD" 集合。
     */
    static Map<String, Map<String, Set<String>>> expectedSignals() {
        Path file = root().resolve("expected/strategies/part.parquet");
        Map<String, Map<String, Set<String>>> byStrategy = new TreeMap<>();
        for (GenericRecord rec : readAll(file)) {
            String sid = String.valueOf(rec.get("strategy_id"));
            String channel = String.valueOf(rec.get("channel"));
            String symbol = String.valueOf(rec.get("symbol"));
            String date = String.valueOf(rec.get("date"));
            byStrategy.computeIfAbsent(sid, k -> new TreeMap<>())
                    .computeIfAbsent(channel, k -> new TreeSet<>())
                    .add(symbol + "|" + date);
        }
        return byStrategy;
    }

    /** generic 读取（BacktestFixtures 复用同一 avro generic 读取路径）。 */
    static List<GenericRecord> readAll(Path file) {
        List<GenericRecord> records = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader
                .<GenericRecord>builder(new LocalInputFile(file))
                .build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                records.add(rec);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("parquet read failed: " + file, e);
        }
        return records;
    }

    static String key(String symbol, LocalDate date) {
        return symbol + "|" + date;
    }
}
