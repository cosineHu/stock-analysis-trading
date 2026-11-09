package com.cosine.stock.domain.backtest;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;

/**
 * numpy/Python 数值口径对齐工具（engine.py 统计计算的移植依赖）。
 *
 * <p>golden 对拍要求 Java 统计输出与 TSP Python 逐值一致（相对容差 1e-9），
 * 因此 round/median/percentile 必须复刻 Python 语义而非 Java 惯例：
 * <ul>
 *   <li><b>pyRound</b>：Python {@code round(v, digits)} 是十进制表示上的
 *       round-half-even（银行家舍入），Java {@link Math#round} 是向正无穷取整——
 *       合成价格常落在 0.005 边界上，必须用 {@link RoundingMode#HALF_EVEN}；</li>
 *   <li><b>median/percentile</b>：{@code np.median} 偶数样本取中间两值均值、
 *       {@code np.percentile} 线性插值口径；</li>
 *   <li><b>均值/标准差</b>：numpy 对连续求和用 pairwise 分块累加，本类用朴素顺序
 *       累加——差异量级 ~1e-15，远低于 1e-9 对拍容差（"统计口径一致"而非"位级一致"）。</li>
 * </ul>
 */
public final class NumericCompat {

    private NumericCompat() {
    }

    /**
     * Python round(v, digits)：十进制表示上的 round-half-even；非有限值原样返回。
     *
     * <p>注意必须用 {@code new BigDecimal(double)} 的<b>精确二进制展开</b>做舍入：
     * {@code BigDecimal.valueOf(double)} 走最短十进制表示（如 2.675），HALF_EVEN 会
     * 得 2.68，而 Python 对精确二进制值（2.674999…8）舍入得 2.67——黄金对拍在
     * 2/4 位小数的 round 边界上要求两者逐位一致。
     */
    public static double pyRound(double value, int digits) {
        if (!Double.isFinite(value)) {
            return value;
        }
        return new BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN).doubleValue();
    }

    /** np.mean：空数组返回 NaN（调用方先判空，与 TSP 的 len 守卫同构）。 */
    public static double mean(double[] values) {
        if (values.length == 0) {
            return Double.NaN;
        }
        double sum = 0.0;
        for (double v : values) {
            sum += v;
        }
        return sum / values.length;
    }

    /** np.std(ddof=0)：sqrt(mean(|x-mean|^2))；空数组返回 NaN。 */
    public static double std(double[] values) {
        if (values.length == 0) {
            return Double.NaN;
        }
        return Math.sqrt(sumSquaredDeviations(values) / values.length);
    }

    /**
     * np.std(ddof=1) 样本标准差（TSP 引擎/因子分组 Sharpe 口径：与主流回测库惯例
     * 一致）；单样本 std=nan → 调用方守卫（{@code len > 1}）落 0。
     */
    public static double stdSample(double[] values) {
        if (values.length == 0) {
            return Double.NaN;
        }
        return Math.sqrt(sumSquaredDeviations(values) / (values.length - 1));
    }

    private static double sumSquaredDeviations(double[] values) {
        double mu = mean(values);
        double sum = 0.0;
        for (double v : values) {
            sum += Math.abs(v - mu) * Math.abs(v - mu);
        }
        return sum;
    }

    /** np.median：排序后偶数样本取中间两值均值；空数组返回 NaN。 */
    public static double median(double[] values) {
        if (values.length == 0) {
            return Double.NaN;
        }
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int n = sorted.length;
        if (n % 2 == 1) {
            return sorted[n / 2];
        }
        return (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;
    }

    /**
     * np.percentile(values, q) 线性插值口径：位置 = q/100 × (n-1)，两侧排序值插值。
     * 插值复刻 numpy {@code _lerp}：t &gt;= 0.5 走 {@code b - (b-a)*(1-t)} 精化分支
     * （与朴素 {@code a + (b-a)*t} 在末位 ulp 上可不同——蒙卡分位对齐 numpy 必需）；
     * 分位边界（整数位）退化即取位。
     */
    public static double percentile(double[] values, double q) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int n = sorted.length;
        if (n == 1) {
            return sorted[0];
        }
        double pos = q / 100.0 * (n - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        if (lo == hi) {
            return sorted[lo];
        }
        double frac = pos - lo;
        if (frac >= 0.5) {
            return sorted[hi] - (sorted[hi] - sorted[lo]) * (1.0 - frac);
        }
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac;
    }
}
