package com.cosine.stock.domain.indicator;

/**
 * 振荡/波动族单日指标值（票 M2-03，纯 domain 无 Spring）。
 *
 * <p>口径 = TSP pipeline.compute_indicators 逐列镜像（复权价上计算，
 * baseline e9359c4fa77e），null = 窗口不足 / NaN-Inf 清洗（禁止补零）：
 * <ul>
 *   <li>macdDif/macdDea/macdHist：EMA12/26 闭式递推（种子 = 首个复权 close），
 *       dif = ema12 − ema26，dea = dif 的 EMA9，hist = (dif − dea)×2——
 *       行 0 即非 null（dif₀ = dea₀ = hist₀ = 0）；</li>
 *   <li>rsi6/rsi14/rsi24（<b>TSP 实际窗口 6/14/24，无 rsi_12</b>）：
 *       gain/loss 的 Wilder 平滑（α=1/n），首行 gain=loss=0 → RSI 行 0 = 0；</li>
 *   <li>bollUpper/bollLower（<b>TSP 无 boll_mid 列</b>）：ma20 ± 2×样本标准差
 *       （ddof=1），行数 &lt; 20 → null；</li>
 *   <li>kdjK/kdjD/kdjJ：RSV 的 9 日窗（ln9/hn9）→ K = EMA(RSV, α=1/3)
 *       （种子 = 首个 RSV，<b>非 50</b>）→ D = EMA(K) → J = 3K − 2D，
 *       行数 &lt; 9 → null；</li>
 *   <li>atr14：TR = max(high−low, |high−prevClose|, |low−prevClose|)
 *       （首行 TR = high−low）的 Wilder 平滑（α=1/14）——行 0 即非 null。</li>
 * </ul>
 */
public record OscillatorVolatilityIndicators(
        Double macdDif,
        Double macdDea,
        Double macdHist,
        Double rsi6,
        Double rsi14,
        Double rsi24,
        Double bollUpper,
        Double bollLower,
        Double kdjK,
        Double kdjD,
        Double kdjJ,
        Double atr14) {
}
