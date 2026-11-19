package com.cosine.stock.domain.backtest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 基准族指标（M16-P2，VT 吸收件3）：策略净值 vs 指数收盘的对齐日比较。
 *
 * <p><b>口径</b>：输入为「同日期轴」的两条序列——策略逐日净值与指数逐日收盘。
 * 只在<b>双方都有值</b>的日期上做差分（缺口日整日剔除，不插值不补齐：指数数据面
 * 有真实断档，插值即造数）。对齐日数 &lt; {@value #MIN_ALIGN_DAYS} → 全部返回
 * null（样本不足如实标注，DSA「样本不足不校准」同款纪律）。
 *
 * <p><b>只适用 portfolio 路径</b>：independent 模式的 equity_curve 是「退出日样本
 * 收益曲线」（非账户净值、有交易日缺口），在其上算 beta/IR 是臆造精度——调用方
 * 只对 portfolio 传参。
 */
public final class BenchmarkMetrics {

    /** 对齐日数下限（少于该值不出指标）。 */
    public static final int MIN_ALIGN_DAYS = 20;

    /** 年化因子（与开普口径 sharpe/sortino 一致）。 */
    private static final double SQRT_252 = Math.sqrt(252.0);

    /** 跟踪误差视为 0 的阈值（浮点尾差容差；低于此值 IR 不可定义）。 */
    private static final double TRACKING_EPS = 1e-12;

    private BenchmarkMetrics() {
    }

    /**
     * @param navDates    策略净值日期（升序，ISO 字符串）
     * @param navValues   同日策略净值
     * @param benchCloses 指数收盘按日期索引（键同 ISO 字符串）
     * @return 指标块；样本不足 → 全 null（{@code coverageDays} 仍如实给出对齐日数）
     */
    public static SimStats.BenchmarkMetrics compute(List<String> navDates, List<Double> navValues,
                                                    Map<String, Double> benchCloses) {
        List<String> dates = new ArrayList<>();
        List<Double> navs = new ArrayList<>();
        List<Double> benchs = new ArrayList<>();
        int n = Math.min(navDates.size(), navValues.size());
        for (int i = 0; i < n; i++) {
            Double bench = benchCloses.get(navDates.get(i));
            Double nav = navValues.get(i);
            if (bench == null || !(bench > 0) || nav == null || !(nav > 0)) {
                continue;   // 缺口日剔除（不插值）
            }
            dates.add(navDates.get(i));
            navs.add(nav);
            benchs.add(bench);
        }
        int coverage = dates.size();
        if (coverage < MIN_ALIGN_DAYS) {
            return new SimStats.BenchmarkMetrics(null, null, null, null, null, coverage);
        }
        double navReturn = navs.get(coverage - 1) / navs.get(0) - 1.0;
        double benchReturn = benchs.get(coverage - 1) / benchs.get(0) - 1.0;
        double excessReturn = navReturn - benchReturn;

        int m = coverage - 1;
        double[] navRet = new double[m];
        double[] benchRet = new double[m];
        double[] diff = new double[m];
        for (int i = 1; i < coverage; i++) {
            navRet[i - 1] = navs.get(i) / navs.get(i - 1) - 1.0;
            benchRet[i - 1] = benchs.get(i) / benchs.get(i - 1) - 1.0;
            diff[i - 1] = navRet[i - 1] - benchRet[i - 1];
        }
        Double beta = beta(navRet, benchRet);
        double meanDiff = NumericCompat.mean(diff);
        double sdDiff = NumericCompat.stdSample(diff);
        // 跟踪误差 ≈0（完全跟踪，含浮点尾差）→ 两个指标都不可定义：给 0 会
        // 让客户端把「无偏离」误读成「精确跟踪」，如实 null 更诚实
        boolean trackingZero = !(sdDiff > TRACKING_EPS);
        Double trackingError = diff.length > 1 && !trackingZero
                ? NumericCompat.pyRound(sdDiff * SQRT_252, 4) : null;
        Double informationRatio = !trackingZero && trackingError != null && trackingError > 0
                ? NumericCompat.pyRound(meanDiff / sdDiff * SQRT_252, 4) : null;
        return new SimStats.BenchmarkMetrics(
                NumericCompat.pyRound(benchReturn, 4),
                NumericCompat.pyRound(excessReturn, 4),
                beta,
                trackingError,
                informationRatio,
                coverage);
    }

    /** beta = cov(nav, bench) / var(bench)（样本口径 ddof=1）；bench 方差 0 → null。 */
    private static Double beta(double[] navRet, double[] benchRet) {
        if (navRet.length < 2) {
            return null;
        }
        double meanNav = NumericCompat.mean(navRet);
        double meanBench = NumericCompat.mean(benchRet);
        double cov = 0.0;
        double varBench = 0.0;
        for (int i = 0; i < navRet.length; i++) {
            cov += (navRet[i] - meanNav) * (benchRet[i] - meanBench);
            varBench += (benchRet[i] - meanBench) * (benchRet[i] - meanBench);
        }
        if (varBench <= 0) {
            return null;
        }
        return NumericCompat.pyRound(cov / varBench, 4);
    }
}
