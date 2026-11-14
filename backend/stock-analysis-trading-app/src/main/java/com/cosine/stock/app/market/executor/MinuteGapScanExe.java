package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.config.DataProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.io.LocalInputFile;
import org.springframework.stereotype.Component;

/**
 * 分钟数据完整性体检（TSP {@code app/services/minute_gaps.py} 对偶）。
 *
 * <p><b>只读本地分区，不发网络请求</b>：体检回答的是「我手上的分钟数据完整吗」，
 * 不是「源上有没有」。补拉动作（{@code repair_minute_gaps}）需要抓数管道，本仓
 * 没有对应能力，那边如实拒绝。
 *
 * <p><b>判据逐条对齐上游</b>：
 * <ul>
 *   <li>整日 240 根为满，但<b>容差 0.9</b>——少于 {@code 216} 根才算残缺
 *       （上游注释：「与 get_minute 的 0.9 同口径，避免两处结论互相矛盾」）。
 *       只按 240 判会把「缺 5 根」的正常数据全报成缺口。</li>
 *   <li><b>当日未收盘按已过分钟折算</b>：盘中扫描时拿 240 当分母会满屏假缺口。</li>
 *   <li><b>零成交标的排除</b>：整日 volume/amount 全 0 且同日日线也无成交证据的
 *       标的日不计缺口（停牌股不该被报成「缺 240 根」）。日线读不到时<b>不做</b>
 *       这个排除——宁可多报，也不虚构「它是停牌」。</li>
 * </ul>
 *
 * <p>性能：每个分区文件只打开一次（不是每标的一次）。全市场分钟可能上百万行，
 * 按 symbol 逐个 {@code readDay} 会退化成 O(n²) 的文件扫描。
 */
@Component
public class MinuteGapScanExe {

    /** 整日满额根数（09:30–11:30 + 13:00–15:00，每分钟一根）。 */
    static final int FULL_DAY_BARS = 240;
    /** 完整性容差：与上游 COMPLETE_RATIO 同口径。 */
    static final double COMPLETE_RATIO = 0.9;
    /** 单次返回缺口行上限。 */
    static final int MAX_GAP_ROWS = 2000;

    private static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");

    private final Path minuteDir;
    private final Path dailyDir;

    public MinuteGapScanExe(DataProperties dataProperties) {
        this.minuteDir = Paths.get(dataProperties.getDir(), "kline_minute");
        this.dailyDir = Paths.get(dataProperties.getDir(), "kline_daily");
    }

    /** 一条缺口。 */
    public record Gap(String symbol, String date, int actualBars, int expectedBars,
                      int missingBars, String firstTime, String lastTime) {
    }

    /** 体检结果（形状对齐前端 {@code api.minuteGaps}）。 */
    public record Report(String status, int scannedDates, int scannedSymbols,
                         List<String> completeDates, int inactiveSymbolDays,
                         List<Gap> gaps, List<Map<String, Object>> summaryByDate,
                         boolean truncated, int limit) {
    }

    /**
     * 扫描分区（新→旧）。
     *
     * @param symbols 限定标的（空 = 全表）
     * @param dates   限定日期（空 = 全部分区）
     */
    public Report scan(List<String> symbols, List<String> dates, int limit) {
        int capped = Math.max(1, Math.min(limit, MAX_GAP_ROWS));
        List<LocalDate> partitions = partitionDatesDesc();
        if (!dates.isEmpty()) {
            Set<LocalDate> wanted = new LinkedHashSet<>();
            for (String d : dates) {
                try {
                    wanted.add(LocalDate.parse(d.trim()));
                } catch (RuntimeException ignored) {
                    // 非法日期忽略：调用方传的是 UI 选择，不因一个坏值整批失败
                }
            }
            partitions = partitions.stream().filter(wanted::contains).toList();
        }

        Set<String> symbolFilter = new LinkedHashSet<>();
        for (String s : symbols) {
            if (s != null && !s.isBlank()) {
                symbolFilter.add(s.trim());
            }
        }

        List<Gap> gaps = new ArrayList<>();
        List<String> completeDates = new ArrayList<>();
        List<Map<String, Object>> summary = new ArrayList<>();
        Set<String> seenSymbols = new LinkedHashSet<>();
        int inactiveDays = 0;
        int scannedDates = 0;

        for (LocalDate date : partitions) {
            int expected = expectedBars(date);
            if (expected == 0) {
                continue;                     // 当日尚未开盘，不参与判定
            }
            Map<String, DayStat> stats = readPartition(date, symbolFilter);
            if (stats.isEmpty()) {
                continue;
            }
            scannedDates++;
            int gapSymbols = 0;
            int missingTotal = 0;
            int threshold = (int) Math.floor(expected * COMPLETE_RATIO);

            for (var e : stats.entrySet()) {
                String symbol = e.getKey();
                DayStat st = e.getValue();
                seenSymbols.add(symbol);
                if (st.zeroActivity() && !hasDailyActivity(date, symbol)) {
                    inactiveDays++;           // 停牌/无成交：不算缺口
                    continue;
                }
                if (st.bars() >= threshold) {
                    continue;
                }
                int missing = Math.max(0, expected - st.bars());
                gapSymbols++;
                missingTotal += missing;
                if (gaps.size() < capped) {
                    gaps.add(new Gap(symbol, date.toString(), st.bars(), expected, missing,
                            st.firstTime(), st.lastTime()));
                }
            }
            if (gapSymbols == 0) {
                completeDates.add(date.toString());
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", date.toString());
            row.put("gap_symbols", gapSymbols);
            row.put("missing_bars", missingTotal);
            row.put("expected_bars", expected);
            summary.add(row);
        }

        return new Report("ok", scannedDates, seenSymbols.size(), completeDates, inactiveDays,
                gaps, summary, gaps.size() >= capped, capped);
    }

    private record DayStat(int bars, String firstTime, String lastTime, boolean zeroActivity) {
    }

    /** 单次遍历分区文件，按标的聚合根数/首末分钟/是否全零成交。 */
    private Map<String, DayStat> readPartition(LocalDate date, Set<String> symbolFilter) {
        Path file = minuteDir.resolve("date=" + date).resolve("part.parquet");
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        // 每标的可变累加器（遍历完再固化成 record）
        Map<String, int[]> bars = new LinkedHashMap<>();
        Map<String, long[]> span = new LinkedHashMap<>();
        Set<String> nonZero = new LinkedHashSet<>();
        Map<String, Set<Long>> minuteKeys = new LinkedHashMap<>();

        try (var reader = AvroParquetReader.<GenericRecord>builder(new LocalInputFile(file)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                Object symbolValue = rec.get("symbol");
                if (symbolValue == null) {
                    continue;
                }
                String symbol = String.valueOf(symbolValue);
                if (!symbolFilter.isEmpty() && !symbolFilter.contains(symbol)) {
                    continue;
                }
                Object tsValue = rec.get("ts_ms");
                if (!(tsValue instanceof Number tsNumber)) {
                    continue;
                }
                long ts = tsNumber.longValue();
                minuteKeys.computeIfAbsent(symbol, k -> new LinkedHashSet<>()).add(ts / 60_000L);
                long[] s = span.computeIfAbsent(symbol, k -> new long[]{Long.MAX_VALUE, Long.MIN_VALUE});
                s[0] = Math.min(s[0], ts);
                s[1] = Math.max(s[1], ts);
                bars.computeIfAbsent(symbol, k -> new int[1]);
                if (nonZero(rec.get("volume")) || nonZero(rec.get("amount"))) {
                    nonZero.add(symbol);
                }
            }
        } catch (Exception e) {
            return Map.of();
        }

        Map<String, DayStat> stats = new LinkedHashMap<>();
        for (var e : minuteKeys.entrySet()) {
            String symbol = e.getKey();
            long[] s = span.get(symbol);
            stats.put(symbol, new DayStat(e.getValue().size(),
                    s[0] == Long.MAX_VALUE ? null : hm(s[0]),
                    s[1] == Long.MIN_VALUE ? null : hm(s[1]),
                    !nonZero.contains(symbol)));
        }
        return stats;
    }

    /**
     * 当日应有根数：已收盘 240；盘中按已过分钟折算；未开盘 0（不判定）。
     * 历史日期一律 240。
     */
    int expectedBars(LocalDate date) {
        LocalDate today = LocalDate.now(TRADE_ZONE);
        if (date.isBefore(today)) {
            return FULL_DAY_BARS;
        }
        if (date.isAfter(today)) {
            return 0;
        }
        LocalTime now = LocalTime.now(TRADE_ZONE);
        int minutes = now.getHour() * 60 + now.getMinute();
        if (minutes < 9 * 60 + 30) {
            return 0;
        }
        if (minutes <= 11 * 60 + 30) {
            return minutes - (9 * 60 + 30);
        }
        if (minutes < 13 * 60) {
            return 120;
        }
        if (minutes < 15 * 60) {
            return 120 + (minutes - 13 * 60);
        }
        return FULL_DAY_BARS;
    }

    /** 同日日线是否有成交证据（读不到 → false，即不做「停牌」推断）。 */
    private boolean hasDailyActivity(LocalDate date, String symbol) {
        Path part = dailyDir.resolve("date=" + date).resolve("part.parquet");
        if (!Files.isRegularFile(part)) {
            return false;
        }
        try (var reader = AvroParquetReader.<GenericRecord>builder(new LocalInputFile(part)).build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                if (!symbol.equals(String.valueOf(rec.get("symbol")))) {
                    continue;
                }
                return nonZero(rec.get("volume")) || nonZero(rec.get("amount"));
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private List<LocalDate> partitionDatesDesc() {
        if (!Files.isDirectory(minuteDir)) {
            return List.of();
        }
        try (var partitions = Files.list(minuteDir)) {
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
        } catch (Exception e) {
            return List.of();
        }
    }

    private static boolean nonZero(Object value) {
        return value instanceof Number n && n.doubleValue() != 0.0;
    }

    private static String hm(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).atZone(TRADE_ZONE)
                .toLocalTime().toString().substring(0, 5);
    }
}
