package com.cosine.stock.domain.strategy;

/**
 * 窗口派生特征（票 M2-06）：TSP {@code matrix_feature} 即时计算列的窗口版镜像
 * （收盘/高低价/连板计数上的 shift、滚动、比率——口径逐条对齐
 * external/tick-stock-panel/backend/app/backtest/matrix.py 的
 * _valid_rolling_* / _valid_return_over_bars / _optional_field 语义）。
 *
 * <p>有效 bar 语义：窗口只含有效观测（停牌日无行），滚动按 bar 计数推进；
 * 全窗不满（size &lt; window）→ NaN（ring 缓冲 seen&lt;window 跳过语义）。
 * NaN = 数据不可用，参与比较恒为假（fail-closed，与 numpy NaN 比较一致）；
 * {@link #nanMin}/{@link #nanMax} 镜像 np.fmin/np.fmax（忽略 NaN）。
 */
public final class WindowFeatures {

    private WindowFeatures() {
    }

    /** np.fmin：忽略 NaN 的最小值（双 NaN → NaN）。 */
    public static double nanMin(double a, double b) {
        if (Double.isNaN(a)) {
            return b;
        }
        if (Double.isNaN(b)) {
            return a;
        }
        return Math.min(a, b);
    }

    /** np.fmax：忽略 NaN 的最大值（双 NaN → NaN）。 */
    public static double nanMax(double a, double b) {
        if (Double.isNaN(a)) {
            return b;
        }
        if (Double.isNaN(b)) {
            return a;
        }
        return Math.max(a, b);
    }

    /** prev_close = valid_shift(close, 1)。 */
    public static double prevClose(StrategyWindow w) {
        return w.close(1);
    }

    /**
     * momentum_Nd = close/close.shift(N) − 1（_valid_return_over_bars；
     * 前值缺失或为 0 → NaN）。float32 除法/减法逐位镜像。
     */
    public static double momentum(StrategyWindow w, int bars) {
        double now = w.close(0);
        double past = w.close(bars);
        if (Double.isNaN(past) || past == 0.0 || Double.isNaN(now)) {
            return Double.NaN;
        }
        return F32.sub(F32.div(now, past), 1.0);
    }

    /**
     * high_Nd = 收盘价（非最高价）最近 N 根有效 bar 滚动最大值，<b>含当日</b>
     * （matrix "high_60d" = valid_rolling_max(close, N)）；窗口不满 → NaN。
     */
    public static double rollingCloseMax(StrategyWindow w, int window) {
        if (w.size() < window) {
            return Double.NaN;
        }
        double max = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < window; i++) {
            max = Math.max(max, w.close(i));
        }
        return max;
    }

    /** low_Nd = 收盘价最近 N 根有效 bar 滚动最小值，含当日；窗口不满 → NaN。 */
    public static double rollingCloseMin(StrategyWindow w, int window) {
        if (w.size() < window) {
            return Double.NaN;
        }
        double min = Double.POSITIVE_INFINITY;
        for (int i = 0; i < window; i++) {
            min = Math.min(min, w.close(i));
        }
        return min;
    }

    /**
     * shift(rollingCloseMax(N), 1)：昨日及以前的 N 根收盘最大值
     * （不含当日；窗口 + 前移不满 → NaN）。
     */
    public static double priorRollingCloseMax(StrategyWindow w, int window) {
        if (w.size() < window + 1) {
            return Double.NaN;
        }
        double max = Double.NEGATIVE_INFINITY;
        for (int i = 1; i <= window; i++) {
            max = Math.max(max, w.close(i));
        }
        return max;
    }

    /**
     * annual_vol_20d：日收益（float32）最近 20 个有效值的样本标准差（ddof=1）
     * × √252；不足 21 根 bar（20 个收益）→ NaN。镜像 valid_rolling_std 的
     * float32 存储 + float32 标量乘（√252 在 double 上累计、float32 落盘）。
     */
    public static double annualVol20(StrategyWindow w) {
        int window = 20;
        if (w.size() < window + 1) {
            return Double.NaN;
        }
        double[] returns = new double[window];
        for (int i = 0; i < window; i++) {
            double past = w.close(i + 1);
            if (past == 0.0) {
                return Double.NaN;
            }
            returns[i] = F32.sub(F32.div(w.close(i), past), 1.0);
        }
        double total = 0.0;
        for (double r : returns) {
            total += r;
        }
        double mean = total / window;
        double squared = 0.0;
        for (double r : returns) {
            double delta = r - mean;
            squared += delta * delta;
        }
        return F32.mul(Math.sqrt(squared / (window - 1)), Math.sqrt(252.0));
    }

    /**
     * close_position = (close − low) / (high − low) ∈ [0,1]
     * （_matrix_ratio float32 算术：分母 0/非有限 → NaN）。输入为 enriched
     * 原始 double（非窗口 f32 视图），此处显式 cast 镜像。
     */
    public static double closePosition(StrategyBar b) {
        double numerator = F32.sub(b.close(), b.low());
        double denominator = F32.sub(b.high(), b.low());
        if (!Double.isFinite(numerator) || !Double.isFinite(denominator) || denominator == 0.0) {
            return Double.NaN;
        }
        return F32.div(numerator, denominator);
    }

    /**
     * limit_up_count_Nd：最近 N 根有效 bar 中「连板计数 &gt; 0（= 当日触板）」的
     * 天数（matrix_feature "limit_up_count_60d"：hits=(consecutive_limit_ups&gt;0)
     * 的 valid_rolling_sum；计数缺失按 0 计）。窗口不满 → NaN。
     */
    public static double limitUpCount(StrategyWindow w, int window) {
        if (w.size() < window) {
            return Double.NaN;
        }
        double total = 0.0;
        for (int i = 0; i < window; i++) {
            if (w.consecutiveLimitUps(i) > 0) {
                total += 1.0;
            }
        }
        return total;
    }

    /**
     * 前 lookback 根（不含当日）收盘最小值——np.fmin 链式累积语义
     * （macd_below_zero_revival prior_min）：<b>部分可得即取部分最小</b>
     * （fmin 忽略 NaN，与全窗滚动不同），一无所得 → NaN。
     */
    public static double minOverPriorCloses(StrategyWindow w, int lookback) {
        double min = Double.NaN;
        for (int i = 1; i <= lookback; i++) {
            min = nanMin(min, w.close(i));
        }
        return min;
    }

    /** 前 days 根（不含当日）最高价最大值（platform 整理区间上沿，fmax 链式语义）。 */
    public static double maxOverPriorHighs(StrategyWindow w, int days) {
        double max = Double.NaN;
        for (int i = 1; i <= days; i++) {
            max = nanMax(max, w.high(i));
        }
        return max;
    }

    /** 前 days 根（不含当日）最低价最小值（platform 整理区间下沿，fmin 链式语义）。 */
    public static double minOverPriorLows(StrategyWindow w, int days) {
        double min = Double.NaN;
        for (int i = 1; i <= days; i++) {
            min = nanMin(min, w.low(i));
        }
        return min;
    }

    /**
     * 跌破 MA20 交叉（多个 .py 复用的出场惯用式）：
     * close &lt; ma20 且昨收 ≥ 昨 MA20（任一侧 NaN → false；窗口取值已 f32）。
     */
    public static boolean ma20BreakdownCross(StrategyWindow w) {
        return F32.lt(w.close(0), w.ma20(0)) && F32.ge(w.close(1), w.ma20(1));
    }
}
