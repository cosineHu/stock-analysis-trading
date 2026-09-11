package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 振荡/波动族指标计算器（票 M2-03，纯 domain 无 Spring）。
 *
 * <p>口径逐列镜像 TSP pipeline.compute_indicators 的振荡/波动段
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline e9359c4fa77e）：
 * <pre>
 * _ema12/_ema26 = ewm_mean(close, α=2/(N+1), adjust=False)   种子 = 首个 close
 * macd_dif   = _ema12 − _ema26                               行 0 即非 null（dif₀ = 0）
 * macd_dea   = ewm_mean(macd_dif, α=2/10)                    种子 = dif₀
 * macd_hist  = (macd_dif − macd_dea) × 2
 * _gain/_loss = close.diff() 的正负部（首行 diff=null → 0，polars when(null)→otherwise 语义）
 * rsi_N       = 100 − 100/(1 + avg_gain_N/avg_loss_N')       N=6/14/24（TSP 无 rsi_12）
 *               avg_* = ewm_mean(_gain/_loss, α=1/N)（Wilder 平滑，种子 0）
 *               avg_loss_N' = avg_loss==0 ? 1e-12 : avg_loss
 * _boll_std   = close.rolling_std(20)（样本标准差 ddof=1）     行数 &lt; 20 → null
 * boll_upper/lower = ma20 ± 2×_boll_std（TSP 无 boll_mid 列）
 * _kdj_ln/_kdj_hn = low.rolling_min(9)/high.rolling_max(9)    行数 &lt; 9 → RSV null → K/D/J null
 * rsv   = when(hn − ln &gt; 0).then(100×(close − ln)/(hn − ln))   否则 null
 *         （零分母守卫：9 日窗 high==low——场内货币 ETF/长期无成交标的——该日
 *         RSV 置空，ewm ignore_nulls=True 跳过空值继续递推；与 backtest/matrix
 *         矩阵路径口径一致。旧口径 fill_null(1e-12) 拦不住 0 分母 → NaN 永久
 *         污染 K/D/J，回移植 upstream cc48d51c2 修复，见 checkpoint 2026-09-11）
 * kdj_k = ewm_mean(rsv, α=1/3, ignore_nulls)   种子 = 首个 RSV（非 50）；
 *         RSV null 日输出 null、状态结转（K 保持前值）
 * kdj_d = ewm_mean(kdj_k, α=1/3, ignore_nulls) 种子 = 首个 K；K null 日同跳过
 * kdj_j = 3K − 2D
 * _tr   = max(high−low, |high−prev_close|, |low−prev_close|) 首行 prev_close null
 *         → max_horizontal 忽略 null → TR = high−low
 * atr_14 = ewm_mean(_tr, α=1/14)（Wilder 平滑）               种子 = 首个 TR，行 0 即非 null
 * （全部浮点列落盘前 NaN/Inf → null，镜像 compute_all 清洗）
 * </pre>
 *
 * <p>组合边界（与票02 TrendBasicIndicatorCalculator 同约定）：指标在<b>前复权价</b>上
 * 计算（{@link ForwardAdjustmentCalculator} 复用），停牌行先经 {@link HaltDayFilter}
 * 剔除。家族组合决策：本族与趋势/基础族为<b>并列的族级计算器 + 族级状态</b>
 * （TrendBasic 三件套同构），不并入 TrendBasicIndicators 单一巨型记录——两族
 * 窗口/递推状态互不共享（趋势族 60 close + 5 volume，本族 20 close + 9 high/low +
 * EMA/Wilder/KDJ 递推标量），拆族保持各 record 契约稳定（票02 已落地消费方不动），
 * 全量/增量/便捷路径的「系统」层完全复用票02 约定，非平行体系。
 *
 * <p>增量语义：{@link #newState()} 建态后逐行 {@link #append}——与
 * {@link #compute(List)} 全量折叠共享同一算术，逐位相等
 * （{@code OscillatorVolatilityIndicatorIncrementalTest} 不变量锁定）。
 * 递推标量（EMA/Wilder/K/D/ATR）以<b>原值</b>存于 State、
 * 仅在产出侧清洗（EMA/Wilder/ATR 与 polars ewm 的 NaN 传播语义一致；
 * KDJ 经零分母守卫不再产生 NaN——见 {@link #append}）。
 */
public final class OscillatorVolatilityIndicatorCalculator {

    static final int BOLL_WINDOW = 20;
    static final int KDJ_WINDOW = 9;
    static final int ATR_PERIOD = 14;
    /** TSP Pass 5 实际窗口：6/14/24（无 rsi_12——列名以 pipeline.py 为准）。 */
    static final int[] RSI_PERIODS = {6, 14, 24};
    static final double KDJ_ALPHA = 1.0 / 3.0;
    /** TSP avg_loss==0 时的 RSI 分母替身（when(avg_loss==0).then(1e-12)）。 */
    static final double RSI_ZERO_LOSS_DENOM = 1e-12;

    private OscillatorVolatilityIndicatorCalculator() {
    }

    /** 全量重算（单 symbol，行序即推进序；调用方保证按 date 升序、已停牌过滤）。 */
    public static List<OscillatorVolatilityIndicators> compute(List<KlineRow> adjustedRows) {
        List<OscillatorVolatilityIndicators> out = new ArrayList<>(adjustedRows.size());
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
    public static List<OscillatorVolatilityIndicators> compute(List<KlineRow> rawRows,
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

        List<OscillatorVolatilityIndicators> out = new ArrayList<>(adjusted.size());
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

    private static List<OscillatorVolatilityIndicators> computeSorted(List<KlineRow> rows) {
        rows.sort(Comparator.comparing(KlineRow::date));
        return compute(rows);
    }

    /** 新建（冷启动）增量状态。 */
    public static State newState() {
        return new State();
    }

    /** 追加一行（前复权、已停牌过滤；单 symbol 按 date 升序）并产出该行指标列。 */
    public static OscillatorVolatilityIndicators append(State state, KlineRow adjustedRow) {
        double close = adjustedRow.close();
        double high = adjustedRow.high();
        double low = adjustedRow.low();
        Double prevClose = state.prevClose;

        // ATR（先于 push 取旧 prevClose；首行 TR = high − low）
        double tr = trueRange(high, low, prevClose);
        state.atr = ewm(1.0 / ATR_PERIOD, tr, state.atr);

        // RSI：首行 diff = null → gain = loss = 0（rsiAvgGain/Loss 以 0 初始化 = 首行种子 0）
        double delta = prevClose == null ? 0.0 : close - prevClose;
        double gain = delta > 0 ? delta : 0.0;
        double loss = delta < 0 ? -delta : 0.0;
        double[] rsi = new double[RSI_PERIODS.length];
        for (int i = 0; i < RSI_PERIODS.length; i++) {
            double alpha = 1.0 / RSI_PERIODS[i];
            state.rsiAvgGain[i] = ewm(alpha, gain, state.rsiAvgGain[i]);
            state.rsiAvgLoss[i] = ewm(alpha, loss, state.rsiAvgLoss[i]);
            rsi[i] = rsi(state.rsiAvgGain[i], state.rsiAvgLoss[i]);
        }

        // MACD：EMA12/26 种子 = 首个 close → dif₀ = 0；dea 种子 = dif₀
        state.ema12 = ewm(2.0 / 13.0, close, state.ema12);
        state.ema26 = ewm(2.0 / 27.0, close, state.ema26);
        double dif = state.ema12 - state.ema26;
        state.macdDea = ewm(2.0 / 10.0, dif, state.macdDea);
        double hist = (dif - state.macdDea) * 2;

        // BOLL：ma20 ± 2×样本标准差（ddof=1）；窗口未满 → null
        state.bollCloses.addLast(close);
        if (state.bollCloses.size() > BOLL_WINDOW) {
            state.bollCloses.removeFirst();
        }
        Double bollUpper = null;
        Double bollLower = null;
        if (state.bollCloses.size() == BOLL_WINDOW) {
            double mean = state.meanBollClose();
            double std = state.bollStd(mean);
            bollUpper = mean + 2 * std;
            bollLower = mean - 2 * std;
        }

        // KDJ：9 日窗未满 → RSV null（K/D/J null）；种子 = 首个 RSV/K；
        // 零分母守卫（upstream cc48d51c2 回移植）：9 日窗 high==low → 区间 0 →
        // 该日 RSV 置空且 EWM 跳过空值（ignore_nulls=True 语义）——K/D 状态结转、
        // 该日输出 null、后续非空 RSV 自结转状态恢复递推（不产生 NaN 污染）
        state.kdjHighs.addLast(high);
        state.kdjLows.addLast(low);
        if (state.kdjHighs.size() > KDJ_WINDOW) {
            state.kdjHighs.removeFirst();
            state.kdjLows.removeFirst();
        }
        Double kdjK = null;
        Double kdjD = null;
        if (state.kdjHighs.size() == KDJ_WINDOW) {
            double ln = state.minKdjLow();
            double hn = state.maxKdjHigh();
            double range = hn - ln;
            if (range > 0) {
                double rsv = 100.0 * (close - ln) / range;
                state.kdjK = ewm(KDJ_ALPHA, rsv, state.kdjK);
                kdjK = state.kdjK;
                // D 跟随 K 的首个非 null 值播种（ewm over kdj_k 的 leading-null 语义）
                state.kdjD = ewm(KDJ_ALPHA, kdjK, state.kdjD);
                kdjD = state.kdjD;
            }
        }
        Double kdjJ = kdjK == null ? null : 3 * kdjK - 2 * kdjD;

        state.prevClose = close;

        return new OscillatorVolatilityIndicators(
                clean(dif),
                clean(state.macdDea),
                clean(hist),
                clean(rsi[0]), clean(rsi[1]), clean(rsi[2]),
                cleanNullable(bollUpper), cleanNullable(bollLower),
                cleanNullable(kdjK), cleanNullable(kdjD), cleanNullable(kdjJ),
                clean(state.atr));
    }

    /** ewm_mean(adjust=False) 递推：种子 = 首值，y = α·x + (1−α)·y_prev（NaN 原值传播）。 */
    private static double ewm(double alpha, double value, Double prev) {
        return prev == null ? value : alpha * value + (1 - alpha) * prev;
    }

    /** RSI = 100 − 100/(1 + avg_gain/avg_loss')，avg_loss' = avg_loss==0 ? 1e-12 : avg_loss。 */
    private static double rsi(double avgGain, double avgLoss) {
        double denom = avgLoss == 0 ? RSI_ZERO_LOSS_DENOM : avgLoss;
        return 100.0 - 100.0 / (1.0 + avgGain / denom);
    }

    /** TR = max(high−low, |high−prevClose|, |low−prevClose|)；prevClose null → high−low。 */
    private static double trueRange(double high, double low, Double prevClose) {
        double tr = high - low;
        if (prevClose != null) {
            tr = Math.max(tr, Math.abs(high - prevClose));
            tr = Math.max(tr, Math.abs(low - prevClose));
        }
        return tr;
    }

    /** NaN/Inf → null（TSP compute_all 落盘前清洗镜像，票02 同一语义）。 */
    static Double clean(double value) {
        return Double.isFinite(value) ? value : null;
    }

    private static Double cleanNullable(Double value) {
        return value == null ? null : clean(value);
    }

    /**
     * 增量推进状态（单 symbol）：BOLL 20-close 窗 + KDJ 9-high/low 窗 + 前收 +
     * EMA/Wilder/K/D/ATR 递推标量。递推标量以原值（含 NaN/Inf 污染）留存，
     * null 仅表示「未播种」；由本类 append 独占推进（嵌套类私有字段，
     * LimitStreakCalculator.State 同型）。
     */
    public static final class State {
        private final Deque<Double> bollCloses = new ArrayDeque<>(BOLL_WINDOW);
        private final Deque<Double> kdjHighs = new ArrayDeque<>(KDJ_WINDOW);
        private final Deque<Double> kdjLows = new ArrayDeque<>(KDJ_WINDOW);

        private Double prevClose;
        private Double ema12;
        private Double ema26;
        private Double macdDea;
        private Double kdjK;
        private Double kdjD;
        private Double atr;
        /** 首行种子 0（首行 gain/loss 必为 0）→ 以 0 初始化即闭式对齐。 */
        private final double[] rsiAvgGain = new double[RSI_PERIODS.length];
        private final double[] rsiAvgLoss = new double[RSI_PERIODS.length];

        private State() {
        }

        private double meanBollClose() {
            double sum = 0;
            for (double c : bollCloses) {
                sum += c;
            }
            return sum / bollCloses.size();
        }

        /** 样本标准差（ddof=1，polars rolling_std 默认）；两遍法（先均值后偏差平方）。 */
        private double bollStd(double mean) {
            double sse = 0;
            for (double c : bollCloses) {
                double dev = c - mean;
                sse += dev * dev;
            }
            return Math.sqrt(sse / (bollCloses.size() - 1));
        }

        private double minKdjLow() {
            double min = Double.POSITIVE_INFINITY;
            for (double v : kdjLows) {
                min = Math.min(min, v);
            }
            return min;
        }

        private double maxKdjHigh() {
            double max = Double.NEGATIVE_INFINITY;
            for (double v : kdjHighs) {
                max = Math.max(max, v);
            }
            return max;
        }
    }
}
