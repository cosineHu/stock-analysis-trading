package com.cosine.stock.domain.backtest;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 长表面板 → {@link MarketMatrix} 单入口构建（移植 TSP matrix.py 的
 * {@code build_market_data_matrix} + {@code build_market_matrix} + {@code _delay_signal_matrix}
 * 中撮合消费面）。
 *
 * <p>口径要点（与 TSP 逐条对齐）：
 * <ul>
 *   <li><b>轴编码</b>：时间/标的轴取面板行集合排序去重（{@code _encode_axes}），
 *       (date, symbol) 重复行直接抛错；</li>
 *   <li><b>float32 收敛</b>：价格/score 存储经 float32（numpy float32 矩阵口径），
 *       取用升位 double 与 Python 逐位一致；缺失价记 NaN、缺失量记 0、缺失 score 记 0；</li>
 *   <li><b>tradable 派生</b>：{@code _tradable_matrix}——OHLC 有行情且任一 &gt; 0，
 *       且非「零量 + 四价同价（容差 max(|close|×1e-4, 0.01)，float32 运算）」；</li>
 *   <li><b>信号编码</b>：按信号 id 注入顺序 first-true-wins 记列码（{@code _signal_code_matrix}）；</li>
 *   <li><b>信号右移</b>：{@code _delay_signal_matrix}——open_t+1 口径 delay=1，
 *       信号自信号行右移到<b>下一根有行情的行</b>（停牌缺口不丢信号），
 *       signal_time/code 记信号源行；</li>
 *   <li><b>均线参考价剔除当根</b>：ma5/ma10/ma20 参考列代数剔除当根收盘
 *       （stripped = (window×maN − close)/(window−1)，TSP #388 fallback 路径同口径）。</li>
 * </ul>
 */
public final class MarketMatrixBuilder {

    private MarketMatrixBuilder() {
    }

    /**
     * @param entryDelayBars 入场信号右移行数（open_t+1 → 1，close_t → 0）
     * @param exitDelayBars  出场信号右移行数（同上，可与入场独立配置）
     */
    public static MarketMatrix build(BacktestPanel panel, int entryDelayBars, int exitDelayBars) {
        return build(panel, entryDelayBars, exitDelayBars, false);
    }

    /**
     * @param minuteExitTrigger {@code exit_fill=signal_next_minute} → 出场信号格参考列
     *                          用反解触发线覆写（TSP build_market_matrix_from_signals
     *                          的 minute_exit_trigger 分支；仅 signal_ma*_breakdown /
     *                          signal_ma_dead_5_20 四信号可回放，其余格保留 stripped-MA）
     */
    public static MarketMatrix build(BacktestPanel panel, int entryDelayBars, int exitDelayBars,
                                     boolean minuteExitTrigger) {
        if (panel.rowCount() == 0) {
            throw new IllegalArgumentException("cannot build MarketMatrix from an empty panel");
        }
        TreeSet<LocalDate> timeAxis = new TreeSet<>();
        TreeSet<String> symbolAxis = new TreeSet<>();
        for (int row = 0; row < panel.rowCount(); row++) {
            timeAxis.add(panel.date(row));
            symbolAxis.add(panel.symbol(row));
        }
        List<LocalDate> times = new ArrayList<>(timeAxis);
        List<String> symbols = new ArrayList<>(symbolAxis);
        int timeCount = times.size();
        int assetCount = symbols.size();
        int cellCount = timeCount * assetCount;
        Map<LocalDate, Integer> timeIndex = new HashMap<>();
        for (int t = 0; t < timeCount; t++) {
            timeIndex.put(times.get(t), t);
        }
        Map<String, Integer> assetIndex = new HashMap<>();
        for (int a = 0; a < assetCount; a++) {
            assetIndex.put(symbols.get(a), a);
        }

        float[] open = new float[cellCount];
        float[] high = new float[cellCount];
        float[] low = new float[cellCount];
        float[] close = new float[cellCount];
        float[] volume = new float[cellCount];
        float[] score = new float[cellCount];
        float[] reference = new float[cellCount];
        boolean[] limitUp = new boolean[cellCount];
        boolean[] limitDown = new boolean[cellCount];
        boolean[] rawEntry = new boolean[cellCount];
        boolean[] rawExit = new boolean[cellCount];
        int[] rawEntryCode = new int[cellCount];
        int[] rawExitCode = new int[cellCount];
        boolean[] seen = new boolean[cellCount];
        String[] names = new String[assetCount];
        Arrays.fill(open, Float.NaN);
        Arrays.fill(high, Float.NaN);
        Arrays.fill(low, Float.NaN);
        Arrays.fill(close, Float.NaN);
        Arrays.fill(volume, 0.0f);
        Arrays.fill(score, 0.0f);
        Arrays.fill(reference, Float.NaN);
        Arrays.fill(rawEntryCode, -1);
        Arrays.fill(rawExitCode, -1);

        for (int row = 0; row < panel.rowCount(); row++) {
            int assetId = assetIndex.get(panel.symbol(row));
            int idx = timeIndex.get(panel.date(row)) * assetCount + assetId;
            if (seen[idx]) {
                throw new IllegalArgumentException("MarketMatrix requires unique date/symbol rows: "
                        + panel.symbol(row) + "@" + panel.date(row));
            }
            seen[idx] = true;
            open[idx] = toFloat32(panel.open(row));
            high[idx] = toFloat32(panel.high(row));
            low[idx] = toFloat32(panel.low(row));
            close[idx] = toFloat32(panel.close(row));
            volume[idx] = toFloat32OrZero(panel.volume(row));
            score[idx] = toFloat32OrZero(panel.score(row));
            limitUp[idx] = panel.signalLimitUp(row);
            limitDown[idx] = panel.signalLimitDown(row);
            rawEntry[idx] = panel.entrySignal(row);
            rawExit[idx] = panel.exitSignal(row);
            rawEntryCode[idx] = firstTrueColumn(panel.entrySignalIds(), panel, row, true);
            rawExitCode[idx] = firstTrueColumn(panel.exitSignalIds(), panel, row, false);
            String name = panel.name(row);
            if (!name.isEmpty() && (names[assetId] == null || names[assetId].isEmpty())) {
                names[assetId] = name;
            }
        }

        // reference_price：按参考列注入顺序解析首个有限正值（TSP ma5→ma10→ma20 同序口径）。
        // enriched maN 含当根收盘；盘中成交不可能知道当日收盘，代数剔除当根
        //（stripped = (window×maN − close)/(window−1)，TSP build_market_matrix_from_signals
        //  的 fallback 路径 #388 修复口径——只对 ma5/ma10/ma20 三命名列生效）
        for (int c = 0; c < panel.referenceColumnCount(); c++) {
            String columnName = panel.referenceName(c);
            double[] column = panel.referenceColumnRaw(c);
            int window = strippedWindow(columnName);
            for (int row = 0; row < panel.rowCount(); row++) {
                int idx = timeIndex.get(panel.date(row)) * assetCount
                        + assetIndex.get(panel.symbol(row));
                float value = toFloat32(column[row]);
                if (!Float.isNaN(reference[idx]) || !Float.isFinite(value) || value <= 0f) {
                    continue;
                }
                if (window > 0) {
                    // 剔除当根收盘：float32 域运算（上游 values/close 均 float32 矩阵）
                    double stripped = ((double) window * (double) value - (double) close[idx])
                            / (double) (window - 1);
                    if (Double.isFinite(stripped) && stripped > 0) {
                        reference[idx] = (float) stripped;
                    }
                } else {
                    reference[idx] = value;
                }
            }
        }

        boolean[] tradable = deriveTradable(open, high, low, close, volume);

        // 分钟触发出场参考线：exit_fill=signal_next_minute 时，出场信号格的反解
        // 触发线覆写 stripped-MA 参考列（TSP trigger_mask = signals.exit != 0，
        // 原始信号格、右移前；结果须有限正值，未命中/缺均线格保留原参考）
        if (minuteExitTrigger) {
            int rowCount = panel.rowCount();
            double[] closeRows = new double[rowCount];
            double[] ma5 = null;
            double[] ma10 = null;
            double[] ma20 = null;
            for (int c = 0; c < panel.referenceColumnCount(); c++) {
                switch (panel.referenceName(c)) {
                    case "ma5" -> ma5 = panel.referenceColumnRaw(c);
                    case "ma10" -> ma10 = panel.referenceColumnRaw(c);
                    case "ma20" -> ma20 = panel.referenceColumnRaw(c);
                    default -> {
                    }
                }
            }
            for (int row = 0; row < rowCount; row++) {
                closeRows[row] = (double) close[timeIndex.get(panel.date(row)) * assetCount
                        + assetIndex.get(panel.symbol(row))];
            }
            double[] trigger = MinuteTriggerReference.buildExitTriggerReference(closeRows,
                    ma5, ma10, ma20, rawExitCode, panel.exitSignalIds().toArray(new String[0]));
            for (int row = 0; row < rowCount; row++) {
                if (Double.isFinite(trigger[row]) && trigger[row] > 0) {
                    int idx = timeIndex.get(panel.date(row)) * assetCount
                            + assetIndex.get(panel.symbol(row));
                    reference[idx] = (float) trigger[row];
                }
            }
        }

        // 信号右移（_delay_signal_matrix：在有行情行之间移位，signal_time/code 记信号源）
        int[] entrySignalTime = new int[cellCount];
        int[] entrySignalCode = new int[cellCount];
        int[] exitSignalTime = new int[cellCount];
        int[] exitSignalCode = new int[cellCount];
        Arrays.fill(entrySignalTime, -1);
        Arrays.fill(entrySignalCode, -1);
        Arrays.fill(exitSignalTime, -1);
        Arrays.fill(exitSignalCode, -1);
        boolean[] entry = delaySignal(rawEntry, rawEntryCode, open, high, low, close,
                timeCount, assetCount, entryDelayBars, entrySignalTime, entrySignalCode);
        boolean[] exit = delaySignal(rawExit, rawExitCode, open, high, low, close,
                timeCount, assetCount, exitDelayBars, exitSignalTime, exitSignalCode);

        String[] timestampLabels = new String[timeCount];
        for (int t = 0; t < timeCount; t++) {
            timestampLabels[t] = times.get(t).toString();
        }
        String[] symbolArray = symbols.toArray(new String[0]);
        for (int a = 0; a < assetCount; a++) {
            if (names[a] == null) {
                names[a] = "";
            }
        }

        // M150：hfq 面板逐行携带 cum_t（qfq → null，消费方走原路径）
        double[] scale = null;
        if (panel.hfq()) {
            scale = new double[cellCount];
            for (int row = 0; row < panel.rowCount(); row++) {
                int timeId = timeIndex.get(panel.date(row));
                int assetId = assetIndex.get(panel.symbol(row));
                scale[timeId * assetCount + assetId] = panel.scale(row);
            }
        }
        return new MarketMatrix(timeCount, assetCount, timestampLabels, symbolArray, names,
                widen(open), widen(high), widen(low), widen(close), widen(volume), widen(score),
                entry, exit, tradable, limitUp, limitDown, widen(reference), scale,
                entrySignalTime, exitSignalTime, entrySignalCode, exitSignalCode,
                panel.entrySignalIds().toArray(new String[0]),
                panel.exitSignalIds().toArray(new String[0]));
    }

    private static int firstTrueColumn(List<String> signalIds, BacktestPanel panel, int row,
                                       boolean entrySide) {
        for (int code = 0; code < signalIds.size(); code++) {
            boolean[] column = entrySide ? panel.entrySignalColumnRaw(code)
                    : panel.exitSignalColumnRaw(code);
            if (column[row]) {
                return code;
            }
        }
        return -1;
    }

    /** 均线参考列窗口（TSP (5,ma5)/(10,ma10)/(20,ma20)；其余命名列不剔除当根）。 */
    private static int strippedWindow(String columnName) {
        return switch (columnName) {
            case "ma5" -> 5;
            case "ma10" -> 10;
            case "ma20" -> 20;
            default -> 0;
        };
    }

    /** tradable = 有行情且 OHLC 任一 &gt; 0，且非「零量 + 四价同价」（_tradable_matrix，float32）。 */
    private static boolean[] deriveTradable(float[] open, float[] high, float[] low, float[] close,
                                            float[] volume) {
        boolean[] tradable = new boolean[open.length];
        for (int i = 0; i < open.length; i++) {
            boolean present = Float.isFinite(open[i]) || Float.isFinite(high[i])
                    || Float.isFinite(low[i]) || Float.isFinite(close[i]);
            boolean validOhlc = present
                    && (open[i] > 0f || high[i] > 0f || low[i] > 0f || close[i] > 0f);
            // np.fmax/np.fmin 同语义：NaN 忽略取极值（部分缺失价行 spread 仍有限，可判停牌）
            float maxPrice = open[i];
            float minPrice = open[i];
            maxPrice = fmax(maxPrice, high[i]);
            minPrice = fmin(minPrice, high[i]);
            maxPrice = fmax(maxPrice, low[i]);
            minPrice = fmin(minPrice, low[i]);
            maxPrice = fmax(maxPrice, close[i]);
            minPrice = fmin(minPrice, close[i]);
            float spread = maxPrice - minPrice;
            // 非有限 close 时 tolerance=NaN → 比较恒 false → 不判停牌（numpy NaN 比较同）
            float tolerance = Math.max(Math.abs(close[i]) * 1e-4f, 0.01f);
            boolean suspendedZeroVolume = (volume[i] <= 0f || Float.isNaN(volume[i]))
                    && spread <= tolerance;
            tradable[i] = validOhlc && !suspendedZeroVolume;
        }
        return tradable;
    }

    /** np.fmax：NaN 忽略取大（双 NaN → NaN）。 */
    private static float fmax(float a, float b) {
        if (Float.isNaN(a)) {
            return b;
        }
        if (Float.isNaN(b)) {
            return a;
        }
        return Math.max(a, b);
    }

    /** np.fmin：NaN 忽略取小（双 NaN → NaN）。 */
    private static float fmin(float a, float b) {
        if (Float.isNaN(a)) {
            return b;
        }
        if (Float.isNaN(b)) {
            return a;
        }
        return Math.min(a, b);
    }

    /** 信号右移：raw 信号自信号行移到 delay 根<b>有行情</b>行之后；signal_time/code 记信号源。 */
    private static boolean[] delaySignal(boolean[] raw, int[] rawCode, float[] open, float[] high,
                                         float[] low, float[] close, int timeCount, int assetCount,
                                         int delayBars, int[] outSignalTime, int[] outSignalCode) {
        boolean[] output = new boolean[raw.length];
        for (int assetId = 0; assetId < assetCount; assetId++) {
            List<Integer> rows = new ArrayList<>();
            for (int t = 0; t < timeCount; t++) {
                int idx = t * assetCount + assetId;
                if (Float.isFinite(open[idx]) || Float.isFinite(high[idx])
                        || Float.isFinite(low[idx]) || Float.isFinite(close[idx])) {
                    rows.add(t);
                }
            }
            if (rows.size() <= delayBars) {
                continue;
            }
            for (int sourcePos = 0; sourcePos < rows.size() - delayBars; sourcePos++) {
                if (!raw[rows.get(sourcePos) * assetCount + assetId]) {
                    continue;
                }
                int target = rows.get(sourcePos + delayBars);
                int targetIdx = target * assetCount + assetId;
                output[targetIdx] = true;
                outSignalTime[targetIdx] = rows.get(sourcePos);
                outSignalCode[targetIdx] = rawCode[rows.get(sourcePos) * assetCount + assetId];
            }
        }
        return output;
    }

    private static float toFloat32(double value) {
        // 缺失价记 NaN（numpy null_fill=NaN 同语义）；非有限一律 NaN
        return Double.isFinite(value) ? (float) value : Float.NaN;
    }

    private static float toFloat32OrZero(double value) {
        return Double.isFinite(value) ? (float) value : 0.0f;
    }

    private static double[] widen(float[] values) {
        double[] out = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = values[i];
        }
        return out;
    }
}
