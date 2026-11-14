package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 扩展表序列查询（撤 EXTDATA-501 series 半边；上游 {@code ext_series} 对偶）。
 *
 * <p>两种粒度：
 * <ul>
 *   <li><b>intraday</b>：每标的当天 {@code [HH:MM:SS, value]} 点列，要求配置了
 *       {@code pull.time_field}；时间取时间列第 11 字符起的 8 位（上游
 *       {@code str.slice(11, 8)} 同口径，长度不足 11 则取原值）。</li>
 *   <li><b>daily</b>：近 N 个实际存在分区的每日一值 {@code [YYYY-MM-DD, value]}；
 *       日期列优先 {@code pull.field_map.date} 映射名，其次 {@code date} /
 *       {@code data_date}；同日多行取末个非空值（上游 group_by.last 同语义）。</li>
 * </ul>
 * 值/时间为空或非数值的点剔除（折线不画空点）；无分区 → {@code items: {}} 而非回退窗口。
 */
@Component
public class ExtDataSeriesExe {

    private final ExtDataStore store;

    public ExtDataSeriesExe(ExtDataStore store) {
        this.store = store;
    }

    /** 序列查询；granularity ∈ auto/intraday/daily。 */
    public Map<String, Object> series(String configId, String field, String date, List<String> symbols,
                                      int days, String granularity) {
        ExtDataStore.ExtConfigData config = store.get(configId).orElseThrow(() ->
                new BizException("EXTDATA-404", "配置 '" + configId + "' 不存在"));
        if (!"timeseries".equals(config.mode())) {
            throw new BizException("EXTDATA-002", "仅时序扩展表支持序列查询");
        }
        String effective = granularity == null || granularity.isBlank() || "auto".equals(granularity)
                ? effectiveGranularity(config) : granularity;
        if (!"intraday".equals(effective) && !"daily".equals(effective)) {
            throw new BizException("EXTDATA-002", "granularity 只允许 auto / intraday / daily");
        }
        int window = Math.max(1, Math.min(days, 60));
        return "daily".equals(effective)
                ? dailySeries(config, field, date, symbols, window)
                : intradaySeries(config, field, date, symbols);
    }

    /** 粒度生效值（上游 _granularity_effective）：显式声明 > 无时间列 → daily > 其余 intraday。 */
    private static String effectiveGranularity(ExtDataStore.ExtConfigData config) {
        Map<String, Object> pull = asMap(plain(config.raw().path("pull")));
        Object declared = pull.get("granularity");
        if ("intraday".equals(declared) || "daily".equals(declared)) {
            return String.valueOf(declared);
        }
        String timeField = str(pull.get("time_field"));
        return timeField.isEmpty() ? "daily" : "intraday";
    }

    private Map<String, Object> intradaySeries(ExtDataStore.ExtConfigData config, String field,
                                               String date, List<String> symbols) {
        Map<String, Object> pull = asMap(plain(config.raw().path("pull")));
        String timeField = str(pull.get("time_field"));
        if (timeField.isEmpty()) {
            throw new BizException("EXTDATA-002", "仅配置了时间列 (time_field) 的时序扩展表支持序列查询");
        }
        String day = date == null || date.isBlank() ? store.latestPartitionDate(config.id())
                : requireDate(date);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("config_id", config.id());
        body.put("field", field);
        body.put("granularity", "intraday");
        body.put("date", day);
        if (day == null) {
            body.put("items", Map.of());
            return body;
        }
        List<Map<String, Object>> rows = store.readRows(config.id(), config.mode(), day);
        if (rows.isEmpty() || !hasColumn(config, timeField) || rows.get(0).get(timeField) == null) {
            body.put("items", Map.of());
            return body;
        }
        List<String[]> points = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object symbol = row.get("symbol");
            Object rawTime = row.get(timeField);
            Double value = toDouble(row.get(field));
            if (symbol == null || rawTime == null || value == null) {
                continue;
            }
            String symbolText = String.valueOf(symbol);
            if (!symbols.isEmpty() && !symbols.contains(symbolText)) {
                continue;
            }
            String ts = String.valueOf(rawTime);
            String timeOfDay = ts.length() >= 11 ? ts.substring(11, Math.min(19, ts.length())) : ts;
            if (timeOfDay.isBlank()) {
                continue;
            }
            points.add(new String[]{symbolText, timeOfDay, String.valueOf(value)});
        }
        points.sort((a, b) -> a[0].equals(b[0]) ? a[1].compareTo(b[1]) : a[0].compareTo(b[0]));
        Map<String, List<List<Object>>> items = new LinkedHashMap<>();
        for (String[] p : points) {
            items.computeIfAbsent(p[0], k -> new ArrayList<>())
                    .add(List.of(p[1], Double.parseDouble(p[2])));
        }
        body.put("items", items);
        return body;
    }

    private Map<String, Object> dailySeries(ExtDataStore.ExtConfigData config, String field,
                                            String date, List<String> symbols, int days) {
        List<String> partitions = store.partitionDates(config.id());
        String target = date == null || date.isBlank() ? null : requireDate(date);
        if (target != null) {
            partitions = partitions.stream().filter(p -> p.compareTo(target) <= 0).toList();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("config_id", config.id());
        body.put("field", field);
        body.put("granularity", "daily");
        if (partitions.isEmpty()) {
            body.put("date", null);
            body.put("items", Map.of());
            return body;
        }
        List<String> window = partitions.subList(Math.max(0, partitions.size() - days), partitions.size());
        String first = window.get(0);
        String last = window.get(window.size() - 1);

        Map<String, Object> pullRaw = asMap(plain(config.raw().path("pull")));
        Map<String, Object> fieldMap = asMap(pullRaw.get("field_map"));
        String mappedDate = str(fieldMap.get("date"));
        List<String> dayColCandidates = new ArrayList<>();
        if (!mappedDate.isEmpty()) {
            dayColCandidates.add(mappedDate);
        }
        dayColCandidates.add("date");
        dayColCandidates.add("data_date");

        // symbol → 日期 → 值（同日多行取末个，上游 group_by.last）
        Map<String, Map<String, Double>> bySymbol = new LinkedHashMap<>();
        String dayCol = null;
        for (String partition : window) {
            List<Map<String, Object>> rows = store.readRows(config.id(), config.mode(), partition);
            if (rows.isEmpty()) {
                continue;
            }
            if (dayCol == null) {
                dayCol = dayColCandidates.stream()
                        .filter(c -> rows.get(0).containsKey(c)).findFirst().orElse(null);
            }
            for (Map<String, Object> row : rows) {
                Object symbol = row.get("symbol");
                Double value = toDouble(row.get(field));
                String day = dayCol != null && row.get(dayCol) != null
                        ? String.valueOf(row.get(dayCol)).substring(0,
                                Math.min(10, String.valueOf(row.get(dayCol)).length()))
                        : partition;
                if (symbol == null || value == null || day.compareTo(last) > 0) {
                    continue;
                }
                String symbolText = String.valueOf(symbol);
                if (!symbols.isEmpty() && !symbols.contains(symbolText)) {
                    continue;
                }
                bySymbol.computeIfAbsent(symbolText, k -> new LinkedHashMap<>()).put(day, value);
            }
        }
        Map<String, List<List<Object>>> items = new LinkedHashMap<>();
        bySymbol.forEach((symbol, byDay) -> {
            List<List<Object>> points = new ArrayList<>();
            byDay.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> points.add(List.of(e.getKey(), e.getValue())));
            if (!points.isEmpty()) {
                items.put(symbol, points);
            }
        });
        body.put("date", first + ".." + last);
        body.put("days", window.size());
        body.put("items", items);
        return body;
    }

    private static boolean hasColumn(ExtDataStore.ExtConfigData config, String column) {
        var fields = config.raw().path("fields");
        if (!fields.isArray()) {
            return true;   // 无字段声明时不预判，交给运行时空列判定
        }
        for (var f : fields) {
            if (column.equals(f.path("name").asText(""))) {
                return true;
            }
        }
        return false;
    }

    /** 数值转换：非数值/空 → null（剔除该点，不做 0 填充）。 */
    private static Double toDouble(Object value) {
        if (value == null) {
            return null;
        }
        try {
            double d = Double.parseDouble(String.valueOf(value).trim());
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String requireDate(String raw) {
        try {
            var day = LocalDate.parse(raw.trim());
            if (!day.toString().equals(raw.trim())) {
                throw new IllegalArgumentException();
            }
            return day.toString();
        } catch (RuntimeException e) {
            throw new BizException("EXTDATA-002", "日期格式错误: " + raw);
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static final ObjectMapper VALUE_MAPPER =
            new ObjectMapper();

    private static Object plain(Object node) {
        if (node instanceof JsonNode n) {
            return VALUE_MAPPER.convertValue(n, Object.class);
        }
        return node;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }
}
