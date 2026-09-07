package com.cosine.stock.domain.indicator;

/**
 * 趋势/基础族单日指标值（票 M2-02，纯 domain 无 Spring）。
 *
 * <p>口径 = TSP pipeline.compute_indicators 逐列镜像（复权价上计算，
 * baseline e9359c4fa77e），null = 窗口不足/未披露/NaN-Inf 清洗（禁止补零）：
 * <ul>
 *   <li>maN（N=5/10/20/30/60）：复权 close 的 N 日简单均线，行数 &lt; N → null；</li>
 *   <li>volMa5：volume（含当日）5 日均量，行数 &lt; 5 或窗口含 null volume → null；</li>
 *   <li>volRatio5d：今日量 / 前 5 日均量（<b>不含当日</b>），前置不足 5 或分母 0 → null；</li>
 *   <li>changePct：(close − prevClose) / prevClose（复权价），首行 → null。</li>
 * </ul>
 */
public record TrendBasicIndicators(
        Double ma5,
        Double ma10,
        Double ma20,
        Double ma30,
        Double ma60,
        Double volMa5,
        Double volRatio5d,
        Double changePct) {
}
