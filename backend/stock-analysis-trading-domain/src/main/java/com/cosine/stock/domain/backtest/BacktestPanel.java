package com.cosine.stock.domain.backtest;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 回测长表面板（「长表面板 + 布尔信号序列」的 Java 载体，matrix.py 面板边界的镜像）。
 *
 * <p>行序即面板行序（构建矩阵时按 (date, symbol) 编码轴，不要求行序）；
 * OHLCV/score 以 double 输入，构建矩阵时收敛 float32（TSP 存储口径）。
 * {@code signalLimitUp/signalLimitDown} 为涨跌停一字锁标志（本票由上游/fixture
 * 直接携带，票 02 起由 PriceLimits + instruments 现算）。
 *
 * <p>信号参考列保持注入顺序（TSP {@code _signal_code_matrix} 按信号 id 顺序
 * first-true-wins 编码）；参考列（ma5/ma10/ma20）顺序即 reference_price 解析优先级。
 */
public final class BacktestPanel {

    private final int rowCount;
    private final List<String> symbols;
    private final List<LocalDate> dates;
    private final List<Double> open;
    private final List<Double> high;
    private final List<Double> low;
    private final List<Double> close;
    private final List<Double> volume;
    private final List<Double> score;
    private final List<String> names;
    private final List<Boolean> signalLimitUp;
    private final List<Boolean> signalLimitDown;
    private final List<Boolean> entrySignals;
    private final List<Boolean> exitSignals;
    private final List<String> entrySignalIds;
    private final List<boolean[]> entrySignalColumns;
    private final List<String> exitSignalIds;
    private final List<boolean[]> exitSignalColumns;
    private final List<String> referenceNames;
    private final List<double[]> referenceColumns;
    /** M150：逐行价格缩放（hfq 的 cum_t；qfq 恒 1.0——消费方按 1.0 短路保持原行为）。 */
    private final List<Double> scales;
    private final boolean hfq;

    private BacktestPanel(Builder builder) {
        // 行值列允许 null（score/name/缺失价），不能用 List.copyOf
        this.rowCount = builder.symbols.size();
        this.symbols = List.copyOf(builder.symbols);
        this.dates = List.copyOf(builder.dates);
        this.open = immutable(builder.open);
        this.high = immutable(builder.high);
        this.low = immutable(builder.low);
        this.close = immutable(builder.close);
        this.volume = immutable(builder.volume);
        this.score = immutable(builder.score);
        this.names = immutable(builder.names);
        this.signalLimitUp = List.copyOf(builder.signalLimitUp);
        this.signalLimitDown = List.copyOf(builder.signalLimitDown);
        this.entrySignals = List.copyOf(builder.entrySignals);
        this.exitSignals = List.copyOf(builder.exitSignals);
        this.entrySignalIds = List.copyOf(builder.entrySignalIds);
        this.entrySignalColumns = List.copyOf(builder.entrySignalColumns);
        this.exitSignalIds = List.copyOf(builder.exitSignalIds);
        this.exitSignalColumns = List.copyOf(builder.exitSignalColumns);
        this.referenceNames = List.copyOf(builder.referenceNames);
        this.referenceColumns = List.copyOf(builder.referenceColumns);
        this.scales = immutable(builder.scales);
        this.hfq = builder.hfq;
    }

    private static <T> List<T> immutable(List<T> values) {
        return Collections.unmodifiableList(new ArrayList<>(values));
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

    /** 缺失价/量/score 记 NaN（TSP null_fill 语义；构建器再收敛 float32）。 */
    public double open(int row) {
        return orNaN(open.get(row));
    }

    public double high(int row) {
        return orNaN(high.get(row));
    }

    public double low(int row) {
        return orNaN(low.get(row));
    }

    public double close(int row) {
        return orNaN(close.get(row));
    }

    public double volume(int row) {
        return orNaN(volume.get(row));
    }

    public double score(int row) {
        return orNaN(score.get(row));
    }

    private static double orNaN(Double value) {
        return value == null ? Double.NaN : value;
    }

    public String name(int row) {
        return names.get(row);
    }

    public boolean signalLimitUp(int row) {
        return signalLimitUp.get(row);
    }

    public boolean signalLimitDown(int row) {
        return signalLimitDown.get(row);
    }

    public boolean entrySignal(int row) {
        return entrySignals.get(row);
    }

    public boolean exitSignal(int row) {
        return exitSignals.get(row);
    }

    public List<String> entrySignalIds() {
        return entrySignalIds;
    }

    /** 列快照（防御性拷贝——列数组为面板内部态，外部改写不得影响面板）。 */
    public boolean[] entrySignalColumn(int index) {
        return entrySignalColumns.get(index).clone();
    }

    /** 包内零拷贝通道（MarketMatrixBuilder 同包专用，只读纪律靠调用方契约）。 */
    boolean[] entrySignalColumnRaw(int index) {
        return entrySignalColumns.get(index);
    }

    public List<String> exitSignalIds() {
        return exitSignalIds;
    }

    /** 列快照（防御性拷贝，同 {@link #entrySignalColumn}）。 */
    public boolean[] exitSignalColumn(int index) {
        return exitSignalColumns.get(index).clone();
    }

    /** 包内零拷贝通道（MarketMatrixBuilder 同包专用）。 */
    boolean[] exitSignalColumnRaw(int index) {
        return exitSignalColumns.get(index);
    }

    /** 逐行价格缩放（交易所口径 = 面板价 ÷ scale；qfq 恒 1.0）。 */
    public double scale(int row) {
        if (scales.isEmpty()) {
            return 1.0;
        }
        Double value = scales.get(row);
        return value == null ? 1.0 : value;
    }

    /** true = 后复权面板（价格已按 total 缩放，整手/记账须回交易所口径）。 */
    public boolean hfq() {
        return hfq;
    }

    public int referenceColumnCount() {
        return referenceNames.size();
    }

    public String referenceName(int index) {
        return referenceNames.get(index);
    }

    /** 列快照（防御性拷贝，同 {@link #entrySignalColumn}）。 */
    public double[] referenceColumn(int index) {
        return referenceColumns.get(index).clone();
    }

    /** 包内零拷贝通道（MarketMatrixBuilder 同包专用）。 */
    double[] referenceColumnRaw(int index) {
        return referenceColumns.get(index);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 逐行装配；信号/参考列整列注入（长度须与行数一致，build 时校验）。 */
    public static final class Builder {
        private final List<String> symbols = new ArrayList<>();
        private final List<LocalDate> dates = new ArrayList<>();
        private final List<Double> open = new ArrayList<>();
        private final List<Double> high = new ArrayList<>();
        private final List<Double> low = new ArrayList<>();
        private final List<Double> close = new ArrayList<>();
        private final List<Double> volume = new ArrayList<>();
        private final List<Double> score = new ArrayList<>();
        private final List<String> names = new ArrayList<>();
        private final List<Boolean> signalLimitUp = new ArrayList<>();
        private final List<Boolean> signalLimitDown = new ArrayList<>();
        private final List<Boolean> entrySignals = new ArrayList<>();
        private final List<Boolean> exitSignals = new ArrayList<>();
        private final List<String> entrySignalIds = new ArrayList<>();
        private final List<boolean[]> entrySignalColumns = new ArrayList<>();
        private final List<String> exitSignalIds = new ArrayList<>();
        private final List<boolean[]> exitSignalColumns = new ArrayList<>();
        private final List<Double> scales = new ArrayList<>();
        private boolean hfq;
        private final List<String> referenceNames = new ArrayList<>();
        private final List<double[]> referenceColumns = new ArrayList<>();

        /** 追加一行（score/name 传 null 记为缺失/空名；缺失价记 NaN、缺失量记 0——TSP null_fill 口径）。 */
        /** M150：声明面板为后复权口径（价格已按 total 缩放）。 */
        public Builder hfq(boolean value) {
            this.hfq = value;
            return this;
        }

        public Builder addRow(String symbol, LocalDate date, Double openPrice, Double highPrice,
                              Double lowPrice, Double closePrice, Double volume, Double score,
                              String name, boolean limitUp, boolean limitDown,
                              boolean entry, boolean exit) {
            return addRow(symbol, date, openPrice, highPrice, lowPrice, closePrice, volume, score,
                    name, limitUp, limitDown, entry, exit, 1.0);
        }

        /** 同上并携带该行价格缩放（hfq 的 cum_t；qfq 传 1.0 或走上面重载）。 */
        public Builder addRow(String symbol, LocalDate date, Double openPrice, Double highPrice,
                              Double lowPrice, Double closePrice, Double volume, Double score,
                              String name, boolean limitUp, boolean limitDown,
                              boolean entry, boolean exit, Double scale) {
            symbols.add(symbol);
            dates.add(date);
            open.add(openPrice);
            high.add(highPrice);
            low.add(lowPrice);
            close.add(closePrice);
            this.volume.add(volume);
            this.score.add(score);
            names.add(name == null ? "" : name);
            signalLimitUp.add(limitUp);
            signalLimitDown.add(limitDown);
            entrySignals.add(entry);
            exitSignals.add(exit);
            scales.add(scale == null ? 1.0 : scale);
            return this;
        }

        /** 入场信号参考列（id 通常带 signal_/csg_ 前缀；注入顺序即编码优先级）。 */
        public Builder entrySignalColumn(String signalId, boolean[] column) {
            entrySignalIds.add(signalId);
            entrySignalColumns.add(column.clone());
            return this;
        }

        /** 出场信号参考列。 */
        public Builder exitSignalColumn(String signalId, boolean[] column) {
            exitSignalIds.add(signalId);
            exitSignalColumns.add(column.clone());
            return this;
        }

        /** 参考列（ma5/ma10/ma20 等，注入顺序即 reference_price 解析优先级）。 */
        public Builder referenceColumn(String name, double[] column) {
            referenceNames.add(name);
            referenceColumns.add(column.clone());
            return this;
        }

        public BacktestPanel build() {
            for (int i = 0; i < entrySignalIds.size(); i++) {
                requireLength("entrySignalColumn " + entrySignalIds.get(i),
                        entrySignalColumns.get(i).length);
            }
            for (int i = 0; i < exitSignalIds.size(); i++) {
                requireLength("exitSignalColumn " + exitSignalIds.get(i),
                        exitSignalColumns.get(i).length);
            }
            for (int i = 0; i < referenceNames.size(); i++) {
                requireLength("referenceColumn " + referenceNames.get(i),
                        referenceColumns.get(i).length);
            }
            return new BacktestPanel(this);
        }

        private void requireLength(String label, int length) {
            if (length != symbols.size()) {
                throw new IllegalArgumentException(
                        label + " length " + length + " != panel rows " + symbols.size());
            }
        }
    }
}
