package com.cosine.stock.domain.factor;

import java.util.ArrayList;
import java.util.List;

/**
 * metrics_v2 稳健统计（票 M4-07，TSP {@code app/backtest/stats_v2.py} 逐函数移植，
 * baseline e9359c4fa77e）。运行时零第三方依赖，公式手写与上游一致；
 * 数值由 stats-v2 golden（真跑 stats_v2.py 固定向量）逐值锁定。
 *
 * <p><b>口径</b>（stats_v2.py 模块注解）：IC 序列因 h 日前瞻收益存在 h-1 阶移动
 * 平均自相关，主口径 t 值取 Newey-West HAC（Bartlett 核），滞后 L=h；多因子批量
 * 检验按 Benjamini-Hochberg 步进法控制 FDR；DSR（Bailey &amp; Lopez de Prado 2014）
 * 用于多重试验校正后的夏普显著性，EM = sqrt(V[SR])·((1-γ)Φ⁻¹(1-1/N) + γΦ⁻¹(1-1/(N·e)))，
 * γ 为欧拉-马歇罗尼常数。正态分位数用 Acklam 逆逼近（相对误差 &lt; 1.15e-9）。
 */
public final class FactorStatsV2 {

    public static final double EULER_GAMMA = 0.5772156649015329;

    private FactorStatsV2() {
    }

    /** Newey-West 结果三元组（t 值 / 均值 / NW 标准误）。 */
    public record NewyWest(double tStat, double mean, double se) {
    }

    /** NaN 过滤（stats_v2 _clean_values：None/非有限剔除）。 */
    private static double[] clean(double[] values) {
        int count = 0;
        for (double v : values) {
            if (!Double.isNaN(v) && !Double.isInfinite(v)) {
                count++;
            }
        }
        double[] out = new double[count];
        int i = 0;
        for (double v : values) {
            if (!Double.isNaN(v) && !Double.isInfinite(v)) {
                out[i++] = v;
            }
        }
        return out;
    }

    /**
     * Newey-West HAC 稳健 t 统计量（Bartlett 核）。样本不足（n ≤ lag+2 或 n &lt; 3）
     * 或长方差为零 → null（fail-closed 不给数）。
     */
    public static NewyWest neweyWestT(double[] values, int lag) {
        double[] array = clean(values);
        int n = array.length;
        if (n <= lag + 2 || n < 3) {
            return null;
        }
        double mean = 0;
        for (double v : array) {
            mean += v;
        }
        mean /= n;
        double[] centered = new double[n];
        for (int i = 0; i < n; i++) {
            centered[i] = array[i] - mean;
        }
        // 长方差 S = γ0 + 2 Σ_l w_l γ_l, w_l = 1 - l/(lag+1)（Bartlett）
        double[] gamma = new double[lag + 1];
        for (int lagI = 0; lagI <= lag; lagI++) {
            double dot = 0;
            for (int i = 0; i < n - lagI; i++) {
                dot += centered[i] * centered[i + lagI];
            }
            gamma[lagI] = dot / n;
        }
        double longVariance = gamma[0];
        for (int lagI = 1; lagI <= lag; lagI++) {
            longVariance += 2.0 * (1.0 - lagI / (double) (lag + 1)) * gamma[lagI];
        }
        longVariance = Math.max(longVariance, 0.0);
        double se = Math.sqrt(longVariance / n);
        if (se == 0) {
            return null;
        }
        return new NewyWest(mean / se, mean, se);
    }

    /** 朴素 t 值（std ddof=1）；样本 n &lt; 3 或 std=0 → null。 */
    public static Double naiveT(double[] values) {
        double[] array = clean(values);
        int n = array.length;
        if (n < 3) {
            return null;
        }
        double mean = 0;
        for (double v : array) {
            mean += v;
        }
        mean /= n;
        double sse = 0;
        for (double v : array) {
            sse += (v - mean) * (v - mean);
        }
        double std = Math.sqrt(sse / (n - 1));
        if (std == 0) {
            return null;
        }
        return mean / (std / Math.sqrt(n));
    }

    /** 标准正态双侧 p 值：erfc(|t|/√2)。 */
    public static double normalTwoSidedP(double tStat) {
        return erfc(Math.abs(tStat) / Math.sqrt(2.0));
    }

    /**
     * Benjamini-Hochberg 步进法 q 值（与输入等长，null 透传）。m 取可检验假设数
     * （null 不计入）；q_i = min over j≥rank_i { p_j·m/rank_j }，从大到小单调回填。
     */
    public static List<Double> bhFdrQvalues(List<Double> pvalues) {
        List<Integer> indexes = new ArrayList<>();
        for (int i = 0; i < pvalues.size(); i++) {
            Double p = pvalues.get(i);
            if (p != null && !Double.isNaN(p) && !Double.isInfinite(p)) {
                indexes.add(i);
            }
        }
        List<Double> qvalues = new ArrayList<>(pvalues.size());
        for (int i = 0; i < pvalues.size(); i++) {
            qvalues.add(null);
        }
        if (indexes.isEmpty()) {
            return qvalues;
        }
        int m = indexes.size();
        indexes.sort((a, b) -> Double.compare(pvalues.get(a), pvalues.get(b)));
        double runningMin = Double.POSITIVE_INFINITY;
        for (int reverseRank = indexes.size() - 1; reverseRank >= 0; reverseRank--) {
            int index = indexes.get(reverseRank);
            int rank = reverseRank + 1;
            double candidate = pvalues.get(index) * m / rank;
            runningMin = Math.min(runningMin, candidate);
            qvalues.set(index, Math.min(1.0, runningMin));
        }
        return qvalues;
    }

    /**
     * 标准正态分位数 Acklam 逆逼近（零依赖替代 scipy.stats.norm.ppf）；
     * probability 出 (0,1) 开区间抛 {@link IllegalArgumentException}。
     */
    public static double normalPpf(double probability) {
        if (!(probability > 0.0 && probability < 1.0)) {
            throw new IllegalArgumentException("probability 必须在 (0,1) 开区间");
        }
        double[] a = {-3.969683028665376e+01, 2.209460984245205e+02, -2.759285104469687e+02,
                1.383577518672690e+02, -3.066479806614716e+01, 2.506628277459239e+00};
        double[] b = {-5.447609879822406e+01, 1.615858368580409e+02, -1.556989798598866e+02,
                6.680131188771972e+01, -1.328068155288572e+01};
        double[] c = {-7.784894002430293e-03, -3.223964580411365e-01, -2.400758277161838e+00,
                -2.549732539343734e+00, 4.374664141464968e+00, 2.938163982698783e+00};
        double[] d = {7.784695709041462e-03, 3.224671290700398e-01, 2.445134137142996e+00,
                3.754408661907416e+00};
        double pLow = 0.02425;
        double pHigh = 1 - 0.02425;
        if (probability < pLow) {
            double q = Math.sqrt(-2 * Math.log(probability));
            return (((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5])
                    / ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1);
        }
        if (probability <= pHigh) {
            double q = probability - 0.5;
            double r = q * q;
            return (((((a[0] * r + a[1]) * r + a[2]) * r + a[3]) * r + a[4]) * r + a[5]) * q
                    / (((((b[0] * r + b[1]) * r + b[2]) * r + b[3]) * r + b[4]) * r + 1);
        }
        double q = Math.sqrt(-2 * Math.log(1 - probability));
        return -(((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5])
                / ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1);
    }

    /** N 次独立试验的期望最大夏普 EM（方差 ≤ 0 或单次试验不校正 → 0）。 */
    public static double expectedMaxSharpe(int nTrials, double varianceSharpes) {
        if (nTrials <= 1 || varianceSharpes <= 0) {
            return 0.0;
        }
        double z1 = normalPpf(1.0 - 1.0 / nTrials);
        double z2 = normalPpf(1.0 - 1.0 / (nTrials * Math.E));
        return Math.sqrt(varianceSharpes) * ((1.0 - EULER_GAMMA) * z1 + EULER_GAMMA * z2);
    }

    /**
     * Deflated Sharpe（PSR 对 EM 校正）概率；参数不足（n_obs &lt; 5 / sharpe 非有限）
     * 或分母退化 → null。
     *
     * <p>PSR = Φ( (SR − SR*)·√(n−1) / √(1 − γ₃·SR + (γ₄−1)/4·SR²) )。
     */
    public static Double deflatedSharpePsr(double sharpe, int nObs,
                                           Double skewness, Double kurtosis,
                                           double expectedMaxSharpe) {
        if (nObs < 5 || !Double.isFinite(sharpe)) {
            return null;
        }
        double g3 = skewness == null ? 0.0 : skewness;
        double g4 = kurtosis == null ? 3.0 : kurtosis;
        double denominator = 1.0 - g3 * sharpe + (g4 - 1.0) / 4.0 * sharpe * sharpe;
        if (denominator <= 0) {
            return null;
        }
        double statistic = (sharpe - expectedMaxSharpe) * Math.sqrt(nObs - 1) / Math.sqrt(denominator);
        return 0.5 * (1.0 + erf(statistic / Math.sqrt(2.0)));
    }

    // ------------------------------------------------------- 数学底座（手写）

    /**
     * 误差函数 erf(x)（Python math.erf 对应物——JDK 无 Math.erf，手写零依赖）。
     * 经不完全伽马 P(1/2, x²) 求值：级数（gser）/连分式（gcf）双分支，
     * 相对精度 ~1e-14（golden 逐值锁定）。
     */
    static double erf(double x) {
        if (x < 0) {
            return -erf(-x);
        }
        return incompleteGammaP(0.5, x * x);
    }

    /** 补误差函数 erfc(x) = 1 − erf(x)（x ≥ 0 走不完全伽马 Q，避免 1−ε 消去）。 */
    static double erfc(double x) {
        if (x < 0) {
            return 2.0 - erfc(-x);
        }
        return incompleteGammaQ(0.5, x * x);
    }

    /** 正则化不完全伽马 P(a,x)（NR gser：x &lt; a+1 级数分支）。 */
    private static double incompleteGammaP(double a, double x) {
        if (x < 0 || a <= 0) {
            throw new IllegalArgumentException("invalid arguments for incomplete gamma");
        }
        if (x == 0) {
            return 0;
        }
        if (x < a + 1.0) {
            double ap = a;
            double sum = 1.0 / a;
            double del = sum;
            for (int n = 1; n < 300; n++) {
                ap++;
                del *= x / ap;
                sum += del;
                if (Math.abs(del) < Math.abs(sum) * 1e-16) {
                    break;
                }
            }
            return sum * Math.exp(-x + a * Math.log(x) - logGamma(a));
        }
        return 1.0 - incompleteGammaQ(a, x);
    }

    /** 正则化不完全伽马 Q(a,x)（NR gcf：连分式 + Lentz 改进）。 */
    private static double incompleteGammaQ(double a, double x) {
        if (x < a + 1.0) {
            return 1.0 - incompleteGammaP(a, x);
        }
        final double fpmin = 1e-300;
        double b = x + 1.0 - a;
        double c = 1.0 / fpmin;
        double d = 1.0 / b;
        double h = d;
        for (int i = 1; i < 300; i++) {
            double an = -i * (i - a);
            b += 2.0;
            d = an * d + b;
            if (Math.abs(d) < fpmin) {
                d = fpmin;
            }
            c = b + an / c;
            if (Math.abs(c) < fpmin) {
                c = fpmin;
            }
            d = 1.0 / d;
            double del = d * c;
            h *= del;
            if (Math.abs(del - 1.0) < 1e-16) {
                break;
            }
        }
        return Math.exp(-x + a * Math.log(x) - logGamma(a)) * h;
    }

    /** log Γ(x)（Lanczos 渐近，g=5、N=6 系数组——NR 同款，实况见下方 cof 6 项 + 5.5 位移）。 */
    private static double logGamma(double x) {
        double[] cof = {
                76.18009172947146, -86.50532032941677, 24.01409824083091,
                -1.231739572450155, 0.1208650973866179e-2, -0.5395239384953e-5};
        double y = x;
        double tmp = x + 5.5;
        tmp -= (x + 0.5) * Math.log(tmp);
        double ser = 1.000000000190015;
        for (double element : cof) {
            y++;
            ser += element / y;
        }
        return -tmp + Math.log(2.5066282746310005 * ser / x);
    }
}
