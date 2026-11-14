package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/**
 * 派生指标族计算器（票 M4-04，纯 domain 无 Spring）。
 *
 * <p>口径逐列镜像 TSP pipeline.compute_indicators 的动量/EMA/派生段
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline e9359c4fa77e）：
 * <pre>
 * prev_close   = close.shift(1)                                    首行 null
 * emaN         = ewm_mean(close, α=2/(N+1), adjust=False)          N=5/10/20/30/60
 *                种子 = 首个 close → 行 0 即非 null
 * vol_ma10     = rolling_mean(volume, 10)（含当日）                行数 &lt; 10 或窗口含未披露(null) → null
 * high_60d     = close.rolling_max(60)（<b>close</b> 滚动最大，含当日）  行数 &lt; 60 → null
 * low_60d      = close.rolling_min(60)（<b>close</b> 滚动最小，含当日）  行数 &lt; 60 → null
 * momentum_Nd  = close / close.shift(N) − 1                        N=5/10/20/30/60
 *                前置不足 N 行 → null；分母 0 → inf → 落盘清洗 null
 * amplitude    = when(close.shift(1) &gt; 0)
 *                .then((high − low) / close.shift(1)).otherwise(None)
 *                首行 null；昨收 ≤ 0 → null
 * _daily_pct   = close.pct_change()（= close/prev − 1 简单收益）    首行 null
 * annual_vol_20d = _daily_pct.rolling_std(20) × 252**0.5           样本标准差 ddof=1；
 *                窗口含 null（首行使然）即 null → 首个非 null 在第 21 行
 * （全部浮点列落盘前 NaN/Inf → null，镜像 compute_all 清洗）
 * </pre>
 *
 * <p>组合边界（与票02/03 同约定）：指标在<b>前复权价</b>上计算
 * （{@link ForwardAdjustmentCalculator} 复用），停牌行先经 {@link HaltDayFilter}
 * 剔除。家族组合决策：与趋势/基础族、振荡/波动族并列的<b>第三个族级计算器 +
 * 族级状态</b>（两件套同构），不并入既有 record——本族窗口（60 close +
 * 10 volume + 20 daily_pct）与 EMA 递推标量互不共享，拆族保持既有 record
 * 契约稳定，全量/增量/便捷路径的「系统」层完全复用票02 约定，非平行体系。
 *
 * <p>增量语义：{@link #newState()} 建态后逐行 {@link #append}——与
 * {@link #compute(List)} 全量折叠共享同一算术，逐位相等
 * （{@code DerivedIndicatorIncrementalTest} 不变量锁定）。
 */
public final class DerivedIndicatorCalculator {

    /** 最长收盘窗口（high_60d/low_60d/momentum_60d 的 shift 基准）。 */
    static final int MAX_CLOSE_WINDOW = 60;
    static final int VOL_WINDOW = 10;
    static final int VOLATILITY_WINDOW = 20;
    /** TSP annual_vol_20d 年化系数：252 ** 0.5。 */
    static final double ANNUALIZATION_FACTOR = Math.sqrt(252.0);
    static final int[] EMA_SPANS = {5, 10, 20, 30, 60};
    static final int[] MOMENTUM_LAGS = {5, 10, 20, 30, 60};

    private DerivedIndicatorCalculator() {
    }

    /** 全量重算（单 symbol，行序即推进序；调用方保证按 date 升序、已停牌过滤）。 */
    public static List<DerivedIndicators> compute(List<KlineRow> adjustedRows) {
        List<DerivedIndicators> out = new ArrayList<>(adjustedRows.size());
        State state = newState();
        for (KlineRow row : adjustedRows) {
            out.add(append(state, row));
        }
        return out;
    }

    /**
     * 便捷全量：原始（未复权）行情 + 复权因子 → 停牌过滤 → 前复权 → 逐 symbol 计算。
     * 行序在 symbol 内按 date 升序重排（与 TSP sort(["symbol","date"]) 等价）；
     * 输出按 symbol 首次出现顺序分组拼接。
     */
    public static List<DerivedIndicators> compute(List<KlineRow> rawRows,
                                                  List<AdjustmentFactor> factors) {
        if (rawRows.isEmpty()) {
            return List.of();
        }
        Map<String, List<KlineRow>> bySymbol = new LinkedHashMap<>();
        for (KlineRow row : HaltDayFilter.filter(rawRows)) {
            bySymbol.computeIfAbsent(row.symbol(), s -> new ArrayList<>()).add(row);
        }
        List<KlineRow> adjusted = ForwardAdjustmentCalculator.forwardAdjust(
                bySymbol.values().stream().flatMap(List::stream).toList(), factors);

        List<DerivedIndicators> out = new ArrayList<>(adjusted.size());
        List<KlineRow> current = new ArrayList<>();
        String currentSymbol = adjusted.get(0).symbol();
        for (KlineRow row : adjusted) {
            if (!row.symbol().equals(currentSymbol)) {
                out.addAll(computeSorted(current));
                current = new ArrayList<>();
                currentSymbol = row.symbol();
            }
            current.add(row);
        }
        out.addAll(computeSorted(current));
        return out;
    }

    private static List<DerivedIndicators> computeSorted(List<KlineRow> rows) {
        rows.sort(Comparator.comparing(KlineRow::date));
        return compute(rows);
    }

    /** 新建（冷启动）增量状态。 */
    public static State newState() {
        return new State();
    }

    /** 追加一行（前复权、已停牌过滤；单 symbol 按 date 升序）并产出该行指标列。 */
    public static DerivedIndicators append(State state, KlineRow adjustedRow) {
        double close = adjustedRow.close();
        Double prevClose = state.prevClose;

        // shift 基准在 push 前取：prev_close / momentum 分母 = push 前窗口的 N 行前收盘
        Double momentumBase0 = state.closeLagsBack(MOMENTUM_LAGS[0]);
        Double momentumBase1 = state.closeLagsBack(MOMENTUM_LAGS[1]);
        Double momentumBase2 = state.closeLagsBack(MOMENTUM_LAGS[2]);
        Double momentumBase3 = state.closeLagsBack(MOMENTUM_LAGS[3]);
        Double momentumBase4 = state.closeLagsBack(MOMENTUM_LAGS[4]);

        // _daily_pct（pct_change）：首行 null 入窗（污染前 20 个波动率窗口）
        Double dailyPct = prevClose == null ? null : clean(close / prevClose - 1);

        // EMA：种子 = 首个 close，行 0 即非 null
        state.ema5 = ewm(2.0 / (EMA_SPANS[0] + 1), close, state.ema5);
        state.ema10 = ewm(2.0 / (EMA_SPANS[1] + 1), close, state.ema10);
        state.ema20 = ewm(2.0 / (EMA_SPANS[2] + 1), close, state.ema20);
        state.ema30 = ewm(2.0 / (EMA_SPANS[3] + 1), close, state.ema30);
        state.ema60 = ewm(2.0 / (EMA_SPANS[4] + 1), close, state.ema60);

        state.push(close, adjustedRow.volume(), dailyPct);

        return new DerivedIndicators(
                momentum(close, momentumBase0),
                momentum(close, momentumBase1),
                momentum(close, momentumBase2),
                momentum(close, momentumBase3),
                momentum(close, momentumBase4),
                clean(state.ema5), clean(state.ema10), clean(state.ema20),
                clean(state.ema30), clean(state.ema60),
                cleanNullable(state.rollingStdDailyPct()),
                amplitude(adjustedRow.high(), adjustedRow.low(), prevClose),
                cleanNullable(prevClose),
                state.meanVolume(VOL_WINDOW),
                state.extremeClose(true),
                state.extremeClose(false));
    }

    /** momentum = close/close_(t−N) − 1；分母 null（前置不足）或 0（→ inf）→ null。 */
    private static Double momentum(double close, Double base) {
        if (base == null || base == 0) {
            return null;
        }
        return clean(close / base - 1);
    }

    /** amplitude = (high − low) / prevClose；prevClose null / ≤ 0 → null（when 谓词镜像）。 */
    private static Double amplitude(double high, double low, Double prevClose) {
        if (prevClose == null || prevClose <= 0) {
            return null;
        }
        return clean((high - low) / prevClose);
    }

    /** ewm_mean(adjust=False) 递推：种子 = 首值，y = α·x + (1−α)·y_prev（NaN 原值传播）。 */
    private static double ewm(double alpha, double value, Double prev) {
        return prev == null ? value : alpha * value + (1 - alpha) * prev;
    }

    /** NaN/Inf → null（TSP compute_all 落盘前清洗镜像，票02/03 同一语义）。 */
    static Double clean(double value) {
        return Double.isFinite(value) ? value : null;
    }

    private static Double cleanNullable(Double value) {
        return value == null ? null : clean(value);
    }

    /**
     * 增量推进状态（单 symbol）：60-close 窗（滚动极值 + momentum shift 基准）+
     * 10-volume 窗 + 20-daily_pct 窗 + 前收 + EMA 递推标量。daily_pct 以 null
     * （首行 pct_change）入窗——polars rolling null 语义下窗口含 null 即 null；
     * volume 允许 null（未披露）入窗，污染整窗均值。
     */
    public static final class State {
        private final Deque<Double> closeWindow = new ArrayDeque<>(MAX_CLOSE_WINDOW);
        /** 近 10 个 volume（含当日）；LinkedList 容纳 null=未披露（ArrayDeque 拒绝 null）。 */
        private final Deque<Double> volumeWindow = new LinkedList<>();
        /** 近 20 个日收益（含当日，首行 null）；LinkedList 容纳 null。 */
        private final Deque<Double> dailyPctWindow = new LinkedList<>();

        private Double prevClose;
        private Double ema5;
        private Double ema10;
        private Double ema20;
        private Double ema30;
        private Double ema60;

        private State() {
        }

        private void push(double close, Double volume, Double dailyPct) {
            closeWindow.addLast(close);
            if (closeWindow.size() > MAX_CLOSE_WINDOW) {
                closeWindow.removeFirst();
            }
            volumeWindow.addLast(volume);
            if (volumeWindow.size() > VOL_WINDOW) {
                volumeWindow.removeFirst();
            }
            dailyPctWindow.addLast(dailyPct);
            if (dailyPctWindow.size() > VOLATILITY_WINDOW) {
                dailyPctWindow.removeFirst();
            }
            prevClose = close;
        }

        /**
         * 「不含当日」的 N 行前收盘（= close.shift(N)，push 前调用）：
         * 窗口自尾向头第 N 个元素；不足 N 行 → null。
         */
        private Double closeLagsBack(int lag) {
            if (closeWindow.size() < lag) {
                return null;
            }
            Iterator<Double> it = closeWindow.descendingIterator();
            for (int i = 1; i < lag; i++) {
                it.next();
            }
            return it.next();
        }

        /** 最近 N 个 volume 的均值；不足 N 或窗口含 null（未披露）→ null。 */
        private Double meanVolume(int window) {
            if (volumeWindow.size() < window) {
                return null;
            }
            double sum = 0;
            int n = 0;
            boolean hasNull = false;
            for (Double v : volumeWindow) {
                if (v == null) {
                    hasNull = true;
                } else {
                    sum += v;
                }
                n++;
            }
            return hasNull ? null : sum / n;
        }

        /** daily_pct 窗口样本标准差（ddof=1）× √252 年化；不足 20 或窗口含 null（首行使然）→ null。 */
        private Double rollingStdDailyPct() {
            if (dailyPctWindow.size() < VOLATILITY_WINDOW) {
                return null;
            }
            double sum = 0;
            for (Double v : dailyPctWindow) {
                if (v == null) {
                    return null;
                }
                sum += v;
            }
            double mean = sum / VOLATILITY_WINDOW;
            double sse = 0;
            for (Double v : dailyPctWindow) {
                double dev = v - mean;
                sse += dev * dev;
            }
            return Math.sqrt(sse / (VOLATILITY_WINDOW - 1)) * ANNUALIZATION_FACTOR;
        }

        /** close 窗口极值（含当日）：isMax ? rolling_max(60) : rolling_min(60)；不足 60 → null。 */
        private Double extremeClose(boolean isMax) {
            if (closeWindow.size() < MAX_CLOSE_WINDOW) {
                return null;
            }
            double extreme = isMax ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            for (double v : closeWindow) {
                extreme = isMax ? Math.max(extreme, v) : Math.min(extreme, v);
            }
            return extreme;
        }
    }
}
