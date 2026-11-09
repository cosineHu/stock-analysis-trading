package com.cosine.stock.testfix;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * golden 对拍的通用行表（票01）：列以<b>期望表 schema</b>为发现基准，
 * 行以 (symbol|date) 为键。值类型：String / LocalDate / Double / Long / null。
 * 不可变；{@link #select} 投影与 {@link #retainKeys} 键过滤均返回新表。
 */
public final class GoldenTable {

    private final List<String> columns;
    /** key → (column → value)；TreeMap 保证差异报告键序稳定。 */
    private final Map<String, Map<String, Object>> rows;

    private GoldenTable(List<String> columns, Map<String, Map<String, Object>> rows) {
        this.columns = List.copyOf(columns);
        this.rows = rows;
    }

    public static Builder builder(String... columns) {
        return new Builder(List.of(columns));
    }

    public static Builder builder(List<String> columns) {
        return new Builder(columns);
    }

    public List<String> columns() {
        return columns;
    }

    public Set<String> keys() {
        return rows.keySet();
    }

    /** 指定键的指定列值；行或列不存在返回 null（缺失与 null 等价参与比对语义）。 */
    public Object value(String key, String column) {
        Map<String, Object> row = rows.get(key);
        return row == null ? null : row.get(column);
    }

    public int rowCount() {
        return rows.size();
    }

    /** 列投影（保留行键与顺序语义）。 */
    public GoldenTable select(String... cols) {
        List<String> wanted = List.of(cols);
        for (String c : wanted) {
            if (!columns.contains(c)) {
                throw new IllegalArgumentException("unknown column: " + c);
            }
        }
        Map<String, Map<String, Object>> out = new TreeMap<>();
        rows.forEach((k, row) -> {
            Map<String, Object> projected = new LinkedHashMap<>();
            for (String c : wanted) {
                projected.put(c, row.get(c));
            }
            out.put(k, projected);
        });
        return new GoldenTable(wanted, out);
    }

    /** 键过滤（golden 连板测试跳过窗口头部继承段用）。 */
    public GoldenTable retainKeys(Set<String> keys) {
        Map<String, Map<String, Object>> out = new TreeMap<>();
        rows.forEach((k, row) -> {
            if (keys.contains(k)) {
                out.put(k, new LinkedHashMap<>(row));
            }
        });
        return new GoldenTable(columns, out);
    }

    /** 列剔除（B 组 #11 close_t 封板闸权威/现算口径分叉列豁免用）；缺失列忽略。 */
    public GoldenTable withoutColumn(String column) {
        if (!columns.contains(column)) {
            return this;
        }
        List<String> kept = columns.stream().filter(c -> !c.equals(column)).toList();
        Map<String, Map<String, Object>> out = new TreeMap<>();
        rows.forEach((k, row) -> {
            Map<String, Object> projected = new LinkedHashMap<>();
            for (String c : kept) {
                projected.put(c, row.get(c));
            }
            out.put(k, projected);
        });
        return new GoldenTable(kept, out);
    }

    /** 单列值（stats 计数差值断言用）；多行表取首行，空表抛错。 */
    public Object singleValue(String column) {
        if (rows.isEmpty()) {
            throw new IllegalStateException("no rows");
        }
        return rows.values().iterator().next().get(column);
    }

    public static final class Builder {
        private final List<String> columns;
        private final Map<String, Map<String, Object>> rows = new TreeMap<>();

        private Builder(List<String> columns) {
            Set<String> seen = new LinkedHashSet<>();
            for (String c : columns) {
                if (!seen.add(c)) {
                    throw new IllegalArgumentException("duplicate column: " + c);
                }
            }
            this.columns = columns;
        }

        /** 追加一行：值按 builder 列顺序给出（可变参数须与列数一致）。 */
        public Builder row(String key, Object... values) {
            if (values.length != columns.size()) {
                throw new IllegalArgumentException(
                        "row " + key + ": " + values.length + " values for " + columns.size() + " columns");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < columns.size(); i++) {
                Object v = values[i];
                if (!(v == null || v instanceof String || v instanceof LocalDate
                        || v instanceof Double || v instanceof Long || v instanceof Integer)) {
                    throw new IllegalArgumentException("unsupported value type: " + v.getClass());
                }
                row.put(columns.get(i), v instanceof Integer i2 ? Long.valueOf(i2.longValue()) : v);
            }
            if (rows.putIfAbsent(key, row) != null) {
                throw new IllegalArgumentException("duplicate row key: " + key);
            }
            return this;
        }

        public GoldenTable build() {
            return new GoldenTable(new ArrayList<>(columns), rows);
        }
    }
}
