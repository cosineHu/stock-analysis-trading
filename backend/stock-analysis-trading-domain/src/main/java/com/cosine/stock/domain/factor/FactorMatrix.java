package com.cosine.stock.domain.factor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 因子面板（票 M4-05）：列名 → double[] 的列族面板（dsl.py 求值帧的 Java 载体）。
 *
 * <p>行序契约 = TSP {@code sort(["symbol","date"])}：行按 symbol 升序、symbol 内
 * date 升序——时序算子在 symbol 段内滚动（{@link FactorMatrix#segmentStart}），
 * 截面算子按 date 分组（同交易日跨标的行集合，构建期预索引为升序行号组）。
 * 缺值 = {@link Double#NaN}（NaN≡null，不补零，与 TSP Polars null 语义对齐）；
 * 列数组共享只读纪律（求值器不得改写）。
 */
public final class FactorMatrix {

    private final int rowCount;
    private final List<String> symbols;
    private final List<LocalDate> dates;
    private final Map<String, double[]> columns;
    private final Segments segments;
    private final DateGroups dateGroups;

    private FactorMatrix(int rowCount, List<String> symbols, List<LocalDate> dates,
                         Map<String, double[]> columns, Segments segments, DateGroups dateGroups) {
        this.rowCount = rowCount;
        this.symbols = symbols;
        this.dates = dates;
        this.columns = columns;
        this.segments = segments;
        this.dateGroups = dateGroups;
    }

    /**
     * 构建面板（行序必须已按 symbol 升序、symbol 内 date 升序——违反即
     * IllegalArgumentException fail-fast；列数组长度须等于行数）。
     */
    public static FactorMatrix of(List<String> symbols, List<LocalDate> dates,
                                  Map<String, double[]> columns) {
        if (symbols.size() != dates.size()) {
            throw new IllegalArgumentException("symbols/dates 行数不一致");
        }
        for (Map.Entry<String, double[]> e : columns.entrySet()) {
            if (e.getValue().length != symbols.size()) {
                throw new IllegalArgumentException(
                        "列 " + e.getKey() + " 长度 " + e.getValue().length + " != 行数 " + symbols.size());
            }
        }
        for (int i = 1; i < symbols.size(); i++) {
            int bySymbol = symbols.get(i).compareTo(symbols.get(i - 1));
            if (bySymbol < 0) {
                throw new IllegalArgumentException("面板未按 (symbol,date) 升序: 行 " + i);
            }
            if (bySymbol == 0 && !dates.get(i).isAfter(dates.get(i - 1))) {
                throw new IllegalArgumentException("面板未按 (symbol,date) 升序: 行 " + i);
            }
        }
        Map<String, double[]> copied = new LinkedHashMap<>();
        columns.forEach((k, v) -> copied.put(k, v.clone()));   // 构造期防御性拷贝（票01 面板同款）
        return new FactorMatrix(symbols.size(), List.copyOf(symbols), List.copyOf(dates),
                Map.copyOf(copied), Segments.scan(symbols), DateGroups.scan(dates));
    }

    /** 追加/覆盖列的派生面板（共享行索引与其余列数组——物化虚拟因子用）。 */
    public FactorMatrix withColumns(Map<String, double[]> added) {
        Map<String, double[]> merged = new LinkedHashMap<>(columns);
        added.forEach((k, v) -> merged.put(k, v.clone()));   // 追加列防御性拷贝
        return new FactorMatrix(rowCount, symbols, dates, Map.copyOf(merged),
                segments, dateGroups);
    }

    public int rowCount() {
        return rowCount;
    }

    public String symbol(int row) {
        return symbols.get(row);
    }

    public LocalDate date(int row) {
        return dates.get(row);
    }

    /** 列快照（防御性拷贝；不存在 → null = E013 fail-closed 语义）。 */
    public double[] column(String name) {
        double[] raw = columns.get(name);
        return raw == null ? null : raw.clone();
    }

    /** 包内零拷贝通道（FactorDsl/FactorMaterializer/FactorTrialIc 同包只读纪律）。 */
    double[] columnRaw(String name) {
        return columns.get(name);
    }

    public boolean hasColumn(String name) {
        return columns.containsKey(name);
    }

    public int segmentCount() {
        return segments.starts.length;
    }

    /** symbol 段起始行（含）。 */
    public int segmentStart(int index) {
        return segments.starts[index];
    }

    /** symbol 段结束行（不含）。 */
    public int segmentEnd(int index) {
        return segments.ends[index];
    }

    public int dateGroupCount() {
        return dateGroups.keys.length;
    }

    public LocalDate dateGroupKey(int index) {
        return dateGroups.keys[index];
    }

    /** 同交易日全部行号快照（升序；截面算子分组；防御性拷贝）。 */
    public int[] dateGroupRows(int index) {
        return dateGroups.rows[index].clone();
    }

    /** symbol 连续段（[start, end) 半开区间）。 */
    private record Segments(int[] starts, int[] ends) {

        static Segments scan(List<String> symbols) {
            if (symbols.isEmpty()) {
                return new Segments(new int[0], new int[0]);
            }
            List<Integer> starts = new ArrayList<>();
            List<Integer> ends = new ArrayList<>();
            starts.add(0);
            for (int i = 1; i < symbols.size(); i++) {
                if (!symbols.get(i).equals(symbols.get(i - 1))) {
                    ends.add(i);
                    starts.add(i);
                }
            }
            ends.add(symbols.size());
            return new Segments(starts.stream().mapToInt(Integer::intValue).toArray(),
                    ends.stream().mapToInt(Integer::intValue).toArray());
        }
    }

    /** 交易日分组（TreeMap 升序——截面 rank 稳定顺序）。 */
    private record DateGroups(LocalDate[] keys, int[][] rows) {

        static DateGroups scan(List<LocalDate> dates) {
            TreeMap<LocalDate, List<Integer>> byDate = new TreeMap<>();
            for (int i = 0; i < dates.size(); i++) {
                byDate.computeIfAbsent(dates.get(i), d -> new ArrayList<>()).add(i);
            }
            LocalDate[] keys = new LocalDate[byDate.size()];
            int[][] rows = new int[byDate.size()][];
            int i = 0;
            for (Map.Entry<LocalDate, List<Integer>> e : byDate.entrySet()) {
                keys[i] = e.getKey();
                rows[i] = e.getValue().stream().mapToInt(Integer::intValue).toArray();
                i++;
            }
            return new DateGroups(keys, rows);
        }
    }
}
