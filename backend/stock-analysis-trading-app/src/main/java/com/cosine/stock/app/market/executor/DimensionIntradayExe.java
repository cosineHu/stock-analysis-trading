package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 板块等权分时（撤 EXTDATA-501 dimension-intraday 半边；上游
 * {@code _dimension_intraday_compute} 的收窄对偶）。
 *
 * <p>口径：{@code pct = 分钟close / ref − 1}（小数制，前端 ×100 显示），
 * ref 优先<b>前一交易日日K收盘</b>（开盘跳空体现在曲线起点），缺失时退化为
 * 当日首根分钟 close（basis = prev_close / first_close / mixed）。
 * 停牌/无成交分钟按成分股 forward-fill 后再等权平均；全市场对照线取逐时间戳
 * 所有可得标的的均值。物理边界外（|pct| > 0.21）的脏点剔除（GH #473 同族）。
 *
 * <p>无分钟分区 / 无成分 / 成员无分钟数据 → 各自诚实状态（no_data / empty），
 * 不造假点列。成分股来自扩展表行（维度标签分隔边界完整匹配，与 dimension-members
 * 同口径），symbol 归一后按裸 6 位代码与分钟K的 thscode 前缀对齐。
 */
@Component
public class DimensionIntradayExe {

    /** 物理边界（上游 _DIMENSION_INTRADAY_PCT_BOUND + EPS 同量级）。 */
    static final double PCT_BOUND = 0.21;
    /** 成分股上限：超过则不做网格化 ffill（上游 _FFILL_CAP 同语义）。 */
    static final int FFILL_CAP = 200;
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private final ExtDataStore store;
    private final ParquetMinuteKlineRepository minuteRepo;
    private final ParquetKlineRepository dailyRepo;

    public DimensionIntradayExe(ExtDataStore store,
                                ParquetMinuteKlineRepository minuteRepo,
                                @Qualifier("parquetKlineRepository") ParquetKlineRepository dailyRepo) {
        this.store = store;
        this.minuteRepo = minuteRepo;
        this.dailyRepo = dailyRepo;
    }

    /** 计算板块/市场等权分时；snapshot_date 可空（缺省最新分钟分区）。 */
    public Map<String, Object> compute(String configId, String field, String value,
                                       String snapshotDate) {
        ExtDataStore.ExtConfigData config = store.get(configId).orElseThrow(() ->
                new BizException("EXTDATA-404", "配置 '" + configId + "' 不存在"));
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty()) {
            throw new BizException("EXTDATA-002", "标签值不能为空");
        }
        List<LocalDate> partitions = minuteRepo.partitionDatesDesc().stream()
                .sorted().toList();   // 升序
        String target = snapshotDate == null || snapshotDate.isBlank()
                ? (partitions.isEmpty() ? null : partitions.get(partitions.size() - 1).toString())
                : requireDate(snapshotDate);
        if (target == null || !partitions.contains(LocalDate.parse(target))) {
            return noData("minute_missing", snapshotDate);
        }
        LocalDate day = LocalDate.parse(target);

        List<Map<String, Object>> extRows = store.readRows(configId, config.mode(), null);
        if (extRows.isEmpty() || extRows.stream().noneMatch(r -> r.containsKey(field))) {
            return empty("no_members", target);
        }
        Pattern pattern = Pattern.compile(
                "(^|[、,，;；|/\\s-])" + Pattern.quote(normalized) + "($|[、,，;；|/\\s-])");
        Set<String> memberBares = new LinkedHashSet<>();
        for (Map<String, Object> row : extRows) {
            Object dim = row.get(field);
            if (dim != null && pattern.matcher(String.valueOf(dim)).find()) {
                Object symbol = row.get("symbol");
                if (symbol != null) {
                    memberBares.add(bare(String.valueOf(symbol)));
                }
            }
        }
        if (memberBares.isEmpty()) {
            return empty("no_members", target);
        }

        List<MinuteKlineRow> bars = minuteRepo.readPartitionAll(day).stream()
                .filter(r -> Double.isFinite(r.close()) && r.close() > 0)
                .toList();
        if (bars.isEmpty()) {
            return noData("minute_empty", target);
        }

        // 前一交易日日K收盘（按日K自身分区倒序找 < target 的最近一个有行分区）
        Map<String, Double> prevClose = prevDailyClose(day);
        // 每标的 ref：prev_close 优先 → 当日首根分钟 close 兜底
        Map<String, Double> ref = new LinkedHashMap<>();
        Map<String, Double> firstClose = new LinkedHashMap<>();
        int nPrev;
        for (MinuteKlineRow bar : bars.stream().sorted(
                Comparator.comparing(MinuteKlineRow::datetime)).toList()) {
            String b = bare(bar.symbol());
            firstClose.putIfAbsent(b, bar.close());
            Double prev = prevClose.get(b);
            if (prev != null && prev > 0) {
                ref.putIfAbsent(b, prev);
            }
        }
        for (String b : firstClose.keySet()) {
            ref.putIfAbsent(b, firstClose.get(b));
        }
        nPrev = (int) ref.entrySet().stream().filter(e ->
                prevClose.containsKey(e.getKey()) && prevClose.get(e.getKey()).equals(e.getValue())).count();
        String basis = nPrev == ref.size() ? "prev_close"
                : nPrev == 0 ? "first_close" : "mixed";

        // 逐时间戳：全市场均值（所有可得标的）+ 成分股等权均值（停牌 ffill）
        Map<LocalDateTime, List<Double>> marketByTime = new LinkedHashMap<>();
        Map<String, Map<LocalDateTime, Double>> pctBySymbol = new LinkedHashMap<>();
        for (MinuteKlineRow bar : bars) {
            String b = bare(bar.symbol());
            Double base = ref.get(b);
            if (base == null || base <= 0) {
                continue;
            }
            double pct = bar.close() / base - 1.0;
            if (Math.abs(pct) > PCT_BOUND) {
                continue;
            }
            LocalDateTime t = bar.datetime();
            marketByTime.computeIfAbsent(t, k -> new ArrayList<>()).add(pct);
            pctBySymbol.computeIfAbsent(b, k -> new LinkedHashMap<>()).put(t, pct);
        }
        Set<LocalDateTime> timeline = new LinkedHashSet<>(marketByTime.keySet());

        Map<LocalDateTime, Double> market = new LinkedHashMap<>();
        for (Map.Entry<LocalDateTime, List<Double>> e : marketByTime.entrySet()) {
            market.put(e.getKey(), round4(avg(e.getValue())));
        }

        // 成分股 ffill（成员数 ≤ 上限时网格化，逐股按时间轴前向填充）
        Set<String> membersWithMinute = new HashSet<>();
        Map<LocalDateTime, List<Double>> sectorByTime = new LinkedHashMap<>();
        List<LocalDateTime> axis = timeline.stream().sorted().toList();
        for (String member : memberBares) {
            Map<LocalDateTime, Double> series = pctBySymbol.get(member);
            if (series == null || series.isEmpty()) {
                continue;
            }
            membersWithMinute.add(member);
            Double carried = null;
            for (LocalDateTime t : axis) {
                Double v = series.get(t);
                if (v != null) {
                    carried = v;
                }
                if (carried != null && memberBares.size() <= FFILL_CAP) {
                    sectorByTime.computeIfAbsent(t, k -> new ArrayList<>()).add(carried);
                } else if (v != null) {
                    sectorByTime.computeIfAbsent(t, k -> new ArrayList<>()).add(v);
                }
            }
        }
        if (membersWithMinute.isEmpty()) {
            Map<String, Object> out = empty("no_member_bars", target);
            out.put("member_count", memberBares.size());
            out.put("members_with_minute", 0);
            return out;
        }

        List<Map<String, Object>> points = new ArrayList<>();
        for (LocalDateTime t : axis) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("time", t.format(HH_MM));
            List<Double> sector = sectorByTime.get(t);
            point.put("sector", sector == null ? null : round4(avg(sector)));
            point.put("market", market.get(t));
            points.add(point);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("date", target);
        out.put("basis", basis);
        out.put("member_count", memberBares.size());
        out.put("members_with_minute", membersWithMinute.size());
        out.put("points", points);
        return out;
    }

    /** 前一交易日收盘：日K分区倒序找第一个 < day 且有行的分区，读全量日K。 */
    private Map<String, Double> prevDailyClose(LocalDate day) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (LocalDate candidate : dailyRepo.partitionDatesDesc()) {
            if (!candidate.isBefore(day)) {
                continue;
            }
            for (KlineRow row : dailyRepo.readPartitionAll(candidate)) {
                if (Double.isFinite(row.close()) && row.close() > 0) {
                    out.putIfAbsent(bare(row.symbol()), row.close());
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        return out;
    }

    private static String bare(String symbol) {
        String s = symbol == null ? "" : symbol.trim();
        int dot = s.indexOf('.');
        return dot > 0 ? s.substring(0, dot) : s;
    }

    private static double avg(List<Double> values) {
        double sum = 0;
        for (double v : values) {
            sum += v;
        }
        return sum / values.size();
    }

    private static Double round4(Double v) {
        return v == null || !Double.isFinite(v) ? null : Math.round(v * 10000.0) / 10000.0;
    }

    private static Map<String, Object> noData(String reason, String date) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "no_data");
        out.put("reason", reason);
        out.put("date", date);
        out.put("points", List.of());
        return out;
    }

    private static Map<String, Object> empty(String reason, String date) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "empty");
        out.put("reason", reason);
        out.put("date", date);
        out.put("points", List.of());
        return out;
    }

    private static String requireDate(String raw) {
        try {
            LocalDate day = LocalDate.parse(raw.trim());
            if (!day.toString().equals(raw.trim())) {
                throw new IllegalArgumentException();
            }
            return day.toString();
        } catch (RuntimeException e) {
            throw new BizException("EXTDATA-002", "日期格式错误: " + raw);
        }
    }
}
