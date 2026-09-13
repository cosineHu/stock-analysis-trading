package com.cosine.stock.domain.quant;

/**
 * Engle-Granger 两步法协整检验（吸收改进项 10，纯 domain 无 Spring）：
 * ①一元 OLS：logP_a = α + β·logP_b + e（β 即对冲比率，闭式解）；
 * ②残差 DF 检验：Δe_t = ρ·e_{t-1} + ε（无滞后简化口径），t = ρ̂/se(ρ̂)；
 * t 小于 EG 协整临界值（残差平稳）→ 拒绝无协整。临界值取 EG 表 n≈100 行
 * （不含趋势）：1% -3.37 / 5% -2.80 / 10% -2.57；小样本（&lt;50）效力有限，
 * 调用方据样本量如实提示。
 */
public final class Cointegration {

        /**
     * EG 协整检验临界值（Davidson-MacKinnon 表，n≈100，带常数无趋势）——
     * **不能用 ADF 单序列常规表**（-3.37/-2.80/-2.57）：残差是估计产物，
     * ρ̂ 分布左移，协整检验临界值显著更严。
     */
    public static final double CRIT_1PCT = -3.90;
    public static final double CRIT_5PCT = -3.34;
    public static final double CRIT_10PCT = -3.04;

    /** 精简对齐样本最少长度（低于此返回 notComputable）。 */
    public static final int MIN_SAMPLE = 30;

    /** 不可计算结果（共同样本不足）。 */
    public static final Result NOT_COMPUTABLE =
            new Result(Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                    false, false, false, Double.NaN, 0);

    /**
     * @param correlation   对数收益 Pearson 相关（短期联动）；NaN = 不可算
     * @param beta          OLS 对冲比率（ΔlogA ≈ β·ΔlogB 对冲用）
     * @param alpha         OLS 截距
     * @param adfStat       残差 DF t 统计量（越小越平稳）
     * @param coint10Pct    10% 显著水平协整
     * @param coint5Pct     5% 显著水平协整
     * @param coint1Pct     1% 显著水平协整
     * @param spreadZScore  最近价差 z-score（(e_last - mean)/std；配对交易入场参考）
     * @param n             对齐样本数
     */
    public record Result(double correlation, double beta, double alpha, double adfStat,
                         boolean coint10Pct, boolean coint5Pct, boolean coint1Pct,
                         double spreadZScore, int n) {
    }

    private Cointegration() {
    }

    /**
     * @param logPriceA 标的 A 对数价格序列（按共同交易日升序对齐）
     * @param logPriceB 标的 B 对数价格序列（同长同序）
     */
    public static Result engleGranger(double[] logPriceA, double[] logPriceB) {
        if (logPriceA == null || logPriceB == null
                || logPriceA.length != logPriceB.length
                || logPriceA.length < MIN_SAMPLE) {
            return NOT_COMPUTABLE;
        }
        int n = logPriceA.length;

        // ① OLS：A = α + β·B
        double[] means = means(logPriceA, logPriceB);
        double cov = 0, varB = 0;
        for (int i = 0; i < n; i++) {
            cov += (logPriceA[i] - means[0]) * (logPriceB[i] - means[1]);
            varB += (logPriceB[i] - means[1]) * (logPriceB[i] - means[1]);
        }
        if (varB == 0) {
            return NOT_COMPUTABLE;
        }
        double beta = cov / varB;
        double alpha = means[0] - beta * means[1];

        // 残差
        double[] resid = new double[n];
        for (int i = 0; i < n; i++) {
            resid[i] = logPriceA[i] - alpha - beta * logPriceB[i];
        }

        // ② 残差 ADF（带常数项规格——EG 表临界值对应 Δe_t = c + ρ·e_{t-1} + ε）：
        // 二元 OLS 闭式解（去均值化）
        int m = n - 1;
        double se = 0, sy = 0;
        for (int t = 0; t < m; t++) {
            se += resid[t];
            sy += resid[t + 1] - resid[t];
        }
        double me = se / m, my = sy / m;
        double sxx = 0, sxy = 0;
        for (int t = 0; t < m; t++) {
            sxx += (resid[t] - me) * (resid[t] - me);
            sxy += (resid[t] - me) * ((resid[t + 1] - resid[t]) - my);
        }
        if (sxx == 0) {
            return NOT_COMPUTABLE;
        }
        double rho = sxy / sxx;
        double intercept = my - rho * me;
        double ssr = 0;
        for (int t = 0; t < m; t++) {
            double u = (resid[t + 1] - resid[t]) - intercept - rho * resid[t];
            ssr += u * u;
        }
        double seRho = Math.sqrt(ssr / (m - 2) / sxx);
        double adfT = seRho == 0 ? Double.NaN : rho / seRho;

        // 对数收益 Pearson 相关（短期联动口径）
        double corr = Double.NaN;
        if (n >= 3) {
            double[] ra = new double[n - 1], rb = new double[n - 1];
            for (int i = 1; i < n; i++) {
                ra[i - 1] = logPriceA[i] - logPriceA[i - 1];
                rb[i - 1] = logPriceB[i] - logPriceB[i - 1];
            }
            double[] rm = means(ra, rb);
            double c = 0, va = 0, vb = 0;
            for (int i = 0; i < ra.length; i++) {
                c += (ra[i] - rm[0]) * (rb[i] - rm[1]);
                va += (ra[i] - rm[0]) * (ra[i] - rm[0]);
                vb += (rb[i] - rm[1]) * (rb[i] - rm[1]);
            }
            corr = (va == 0 || vb == 0) ? Double.NaN : c / Math.sqrt(va * vb);
        }

        // 价差 z-score（全窗口）
        double[] rm2 = means(resid, resid);
        double std = 0;
        for (double v : resid) {
            std += (v - rm2[0]) * (v - rm2[0]);
        }
        std = Math.sqrt(std / n);
        double z = std == 0 ? Double.NaN : (resid[n - 1] - rm2[0]) / std;

        return new Result(corr, beta, alpha, adfT,
                adfT < CRIT_10PCT, adfT < CRIT_5PCT, adfT < CRIT_1PCT, z, n);
    }

    /** 两序列均值 [meanA, meanB]。 */
    private static double[] means(double[] a, double[] b) {
        double sa = 0, sb = 0;
        for (int i = 0; i < a.length; i++) {
            sa += a[i];
            sb += b[i];
        }
        return new double[]{sa / a.length, sb / b.length};
    }
}
