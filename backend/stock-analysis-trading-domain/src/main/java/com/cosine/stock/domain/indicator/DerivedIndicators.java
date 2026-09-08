package com.cosine.stock.domain.indicator;

/**
 * 派生指标族单日指标值（票 M4-04，纯 domain 无 Spring）。
 *
 * <p>口径 = TSP pipeline.compute_indicators 逐列镜像（复权价上计算，
 * baseline e9359c4fa77e），null = 窗口不足 / NaN-Inf 清洗（禁止补零）：
 * <ul>
 *   <li>momentum5d/10d/20d/30d/60d：close_t / close_(t−N) − 1（<b>分母基准 =
 *       N 行前收盘</b>，非 prev_close），前置不足 N 行 → null；分母 0 → inf → null；</li>
 *   <li>ema5/ema10/ema20/ema30/ema60：close 的 ewm_mean(α=2/(N+1), adjust=False)
 *       闭式递推（<b>种子 = 首个复权 close</b>），行 0 即非 null、无预热 null；</li>
 *   <li>annualVol20d：日收益 close/prevClose − 1（<b>简单收益</b>，首行 null）的
 *       20 日样本标准差（ddof=1，窗口含 null 即 null——首行 null 使首个非 null
 *       落在第 21 行）× √252（<b>年化系数 = 252^0.5</b>）；</li>
 *   <li>amplitude：(high − low) / prevClose，prevClose null 或 ≤ 0 → null
 *       （polars when 谓词 null/假 → otherwise(null)）；</li>
 *   <li>prevClose：close.shift(1)，首行 null；</li>
 *   <li>volMa10：volume（含当日）10 日均量，行数 &lt; 10 或窗口含 null → null；</li>
 *   <li>high60d/low60d：<b>复权 close</b>（非 high/low 价）的 60 日滚动极值，
 *       <b>含当日</b>，行数 &lt; 60 → null。</li>
 * </ul>
 */
public record DerivedIndicators(
        Double momentum5d,
        Double momentum10d,
        Double momentum20d,
        Double momentum30d,
        Double momentum60d,
        Double ema5,
        Double ema10,
        Double ema20,
        Double ema30,
        Double ema60,
        Double annualVol20d,
        Double amplitude,
        Double prevClose,
        Double volMa10,
        Double high60d,
        Double low60d) {
}
