package com.cosine.stock.domain.indicator;

/**
 * 单日涨跌停判定价 + 四信号行（TSP pipeline {@code compute_limit_signals} 输出列镜像，
 * 2026-11-21 M53 回移：vendor 前端 StockDailyKChart 的「板/炸/跌/翘」标记与
 * watchlist 涨跌停价列全部消费这些列，Java daily 端点此前收窄投影丢失）。
 *
 * <p>口径（signal_seeds.py 种子条件 + pipeline 判定价列逐条镜像）：
 * <ul>
 *   <li>{@code limitUpPrice} = 生效涨停价 − 0.005 交易所容差（{@code raw_close >= 即涨停}）；
 *       {@code limitDownPrice} = 生效跌停价 + 0.005（{@code raw_close <= 即跌停}）——
 *       容差已烘焙进判定价列，种子条件对判定价做精确比较；</li>
 *   <li>无涨跌幅日 / 首行无昨收 / 参考价非正 → 两价 null，四信号一律 false
 *       （上游「引用判定价的信号条件为 null，下游按未命中处理」）；</li>
 *   <li>{@code signalLimitUp}：raw_close &gt; 0 且 raw_close ≥ limit_up_price；</li>
 *   <li>{@code signalLimitDown}：raw_close &gt; 0 且 raw_close ≤ limit_down_price；</li>
 *   <li>{@code signalBrokenLimitUp}（炸板）：raw_high &gt; 0 且 raw_close &lt; limit_up_price
 *       且 raw_high ≥ limit_up_price；</li>
 *   <li>{@code signalLimitDownRecovery}（翘板）：raw_low &gt; 0 且 raw_close &gt;
 *       limit_down_price 且 raw_low ≤ limit_down_price 且 close &gt; open（前复权口径，
 *       收阳——种子条件 {@code close > field:open}）；</li>
 *   <li>{@code consecutiveUps/Downs}：连板/连跌计数（同一次 walk 的 State，与
 *       {@link LimitStreakCalculator#streaks} 落盘值同源同值）。</li>
 * </ul>
 *
 * <p>仅个股面产出（index 无涨跌幅、ETF 判定口径未接 instruments 哨兵——不伪造，
 * 缺列即 vendor 回退无标记，与上游 ETF 哨兵「无涨跌停限制」语义等价的保守形态）。
 */
public record LimitSignalRow(
        Double limitUpPrice,
        Double limitDownPrice,
        boolean signalLimitUp,
        boolean signalLimitDown,
        boolean signalBrokenLimitUp,
        boolean signalLimitDownRecovery,
        int consecutiveUps,
        int consecutiveDowns) {
}
