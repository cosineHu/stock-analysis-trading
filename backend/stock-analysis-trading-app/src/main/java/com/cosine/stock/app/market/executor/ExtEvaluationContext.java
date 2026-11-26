package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ExtDataStore;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * ext_ 评估截面上下文（M140）：扩展时序数据进入评估面的<b>唯一</b>取值点——
 * 形态对齐选股链 {@code ValuationContext} 先例（引用列一次解析、单次装载、
 * 逐标的取值），值源为 {@link ExtDataStore} 时序分区。
 *
 * <p>对齐口径（上游 ext_factors 双路径的忠实分工）：
 * <ul>
 *   <li><b>评估装载 {@link #load}</b>——严格 PIT：时序分区须<b>恰为</b> as_of
 *       （{@code join on ["symbol","_ext_date"]} 同口径），无前填无回落；分区
 *       缺席 → 该列全 NaN（条件 fail-closed 不命中，上游「缺失 (标的,日期) 为
 *       NaN」同语义）。选股条件 / 信号 / overlay 求值一律走这条。</li>
 *   <li><b>显示装载 {@link #loadDisplay}</b>——请求日分区缺失 → 回落最新分区
 *       （上游 display 路径 {@code _load_ext_value_maps} 刻意的宽松口径）。仅供
 *       ext_columns 行投影，<b>绝不</b>回流条件求值（显示值参与比较 = 拿未来
 *       分区做回放判定）。</li>
 * </ul>
 *
 * <p>行折叠：同分区多行按 symbol 取<b>末行</b>（上游 per-partition
 * {@code group_by last} 同语义）；值经字符串解析为 double——非数值/空/null 跳过
 * （NaN，不补零）。snapshot 表不进本上下文（{@link ExtColumns} 反查即排除）。
 */
@Component
public class ExtEvaluationContext {

    private final ExtDataStore store;

    public ExtEvaluationContext(ExtDataStore store) {
        this.store = store;
    }

    /**
     * 评估截面快照：column → symbol → 原始值（数值列可经 {@link #value} 取 double，
     * 字符串列经 {@link #rawValue} 取原值）；缺格 = NaN / null（fail-closed）。
     */
    public static final class ExtSnapshot {

        private static final ExtSnapshot EMPTY = new ExtSnapshot(Map.of());

        private final Map<String, Map<String, Object>> byColumn;

        ExtSnapshot(Map<String, Map<String, Object>> byColumn) {
            this.byColumn = byColumn;
        }

        /** 全空快照（无引用列调用方的零成本退化——值恒 NaN）。 */
        public static ExtSnapshot empty() {
            return EMPTY;
        }

        /** 标的 × 评估列数值；缺失/非数值 = NaN（比较恒 false，不补零）。 */
        public double value(String symbol, String column) {
            Object raw = rawValue(symbol, column);
            Double v = toDouble(raw);
            return v == null ? Double.NaN : v;
        }

        /**
         * 标的 × 评估列原始值（M143 显示面：string 字段如概念/行业需要原值，
         * 数值列返回其字符串形态的原值）；缺失 = null。
         */
        public Object rawValue(String symbol, String column) {
            Map<String, Object> bySymbol = byColumn.get(column);
            return bySymbol == null ? null : bySymbol.get(symbol);
        }

        /** true = 全列全标的无任何可观测值（全 NaN——运行标注降级用）。 */
        public boolean isEmpty() {
            return byColumn.values().stream().allMatch(Map::isEmpty);
        }
    }

    /**
     * 严格 PIT 截面（评估面唯一入口）：columns 为 {@link ExtColumns#resolve}
     * 已反查的列（value = Target）。分区日期恰为 asOf 才有值，否则该列全 NaN。
     */
    public ExtSnapshot load(LocalDate asOf, Map<String, ExtColumns.Target> columns) {
        if (columns == null || columns.isEmpty()) {
            return ExtSnapshot.empty();
        }
        Map<String, Map<String, Object>> byColumn = new LinkedHashMap<>();
        for (Map.Entry<String, ExtColumns.Target> e : columns.entrySet()) {
            byColumn.put(e.getKey(),
                    partitionValues(e.getValue().configId(), e.getValue().field(), asOf.toString()));
        }
        return new ExtSnapshot(Map.copyOf(byColumn));
    }

    /**
     * 显示截面（ext_columns 行投影专用）：时序表——请求日分区缺失 → 回落最新
     * 分区（上游 display 同语义；asOf null → 直接最新分区）；snapshot 表——
     * 整表最新值（显示面允许「当前值」口径，与评估面的 snapshot 排除形成刻意
     * 双轨：显示拿最新、评估守 PIT）。
     */
    public ExtSnapshot loadDisplay(LocalDate asOf, Map<String, ExtColumns.Target> columns) {
        if (columns == null || columns.isEmpty()) {
            return ExtSnapshot.empty();
        }
        Map<String, Map<String, Object>> byColumn = new LinkedHashMap<>();
        for (Map.Entry<String, ExtColumns.Target> e : columns.entrySet()) {
            ExtColumns.Target target = e.getValue();
            ExtDataStore.ExtConfigData config = store.get(target.configId()).orElse(null);
            if (config == null) {
                byColumn.put(e.getKey(), Map.of());
                continue;
            }
            if (!"timeseries".equals(config.mode())) {
                byColumn.put(e.getKey(), snapshotValues(config, target.field()));
                continue;
            }
            List<String> partitions = store.partitionDates(target.configId());
            String day = null;
            if (asOf != null && partitions.contains(asOf.toString())) {
                day = asOf.toString();
            } else if (!partitions.isEmpty()) {
                day = partitions.get(partitions.size() - 1);
            }
            byColumn.put(e.getKey(), day == null
                    ? Map.of()
                    : partitionValues(target.configId(), target.field(), day));
        }
        return new ExtSnapshot(Map.copyOf(byColumn));
    }

    /** snapshot 表截面：整表行折叠（末行胜；显示面「当前值」口径）。 */
    private Map<String, Object> snapshotValues(ExtDataStore.ExtConfigData config, String field) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map<String, Object> row : store.readSnapshotRows(config.id())) {
            Object symbol = row.get("symbol");
            if (symbol == null) {
                continue;
            }
            Object value = row.get(field);
            if (value != null && !String.valueOf(value).isBlank()) {
                out.put(String.valueOf(symbol), value);
            }
        }
        return out;
    }

    /**
     * 全部可评估列（时序配置 × 声明字段的合成列名，定义序）：自定义信号 /
     * overlay 白名单与 options 面共用。每次调用全扫 config 目录——扩展表为
     * 个位数量级，不设缓存（配置增删即时生效，无失效链要管）。
     */
    public List<String> availableColumns() {
        List<String> out = new ArrayList<>();
        for (ExtDataStore.ExtConfigData config : store.list()) {
            if (!"timeseries".equals(config.mode())) {
                continue;
            }
            for (String field : ExtColumns.declaredFields(config)) {
                out.add(ExtColumns.columnName(config.id(), field));
            }
        }
        return out;
    }

    /** 反查直通（{@link ExtColumns#resolve}）：调用方单一依赖本上下文即可完成解析+装载。 */
    public ExtColumns.Resolution resolve(Collection<String> columns) {
        return ExtColumns.resolve(columns, store);
    }

    /**
     * 显示 spec 存在性（{@code id.field}）：config 在且字段在声明里（snapshot
     * 亦真——显示面允许 snapshot 表，评估面才有时序纪律）。
     */
    public boolean specExists(String configId, String field) {
        return store.get(configId)
                .map(config -> ExtColumns.declaredFields(config).contains(field))
                .orElse(false);
    }

    /** 单列单分区截面：symbol → double（同 symbol 多行末行胜；非数值跳过）。 */
    private Map<String, Object> partitionValues(String configId, String field, String day) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map<String, Object> row : store.readRows(configId, "timeseries", day)) {
            Object symbol = row.get("symbol");
            if (symbol == null) {
                continue;   // 市场级表无 symbol 列：不进标的截面
            }
            Object value = row.get(field);
            if (value != null && !String.valueOf(value).isBlank()) {
                out.put(String.valueOf(symbol), value);   // 末行胜（上游 group_by.last）
            }
        }
        return out;
    }

    /** 非数值/空/null → null（该格 NaN，不补零——ExtDataSeriesExe.toDouble 同口径）。 */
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
}
