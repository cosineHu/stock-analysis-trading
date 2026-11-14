package com.cosine.stock.domain.market.adjustment;

import com.cosine.stock.domain.market.KlineRow;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 前复权因子推导（票14，fuyao 口径主基准——含配股的交易所公式）。
 *
 * <p><b>交易所除权参考价公式</b>（INTEGRATION-PLAN §12.11，与 TSP fuyao 插件
 * {@code _ref_price} 同口径，half-up 舍入 2 位是交易所约定，非银行家舍入）：
 * <pre>ref = round2( (P − D + AR×AP) / (1 + S + AR) )</pre>
 * 其中 P=除权前收盘价、D=每股现金分红、S=每股送股率（含转增）、
 * AR=配股比例、AP=配股价。
 *
 * <p><b>单事件因子</b>（TSP adj_factor.ex_factor 契约，非累积）：
 * <pre>factor(event) = P / ref</pre>
 *
 * <p><b>前复权约定</b>（与 TSP pipeline._apply_adj_factor 完全一致）：
 * <pre>adjusted(date) = raw(date) / ∏ factor(e), ∀ e.exDate &gt; date</pre>
 * 即除权日当天的价格<b>不</b>再除以当日事件的因子（该价格已反映除权缺口）；
 * 历史价格除以其后所有事件因子的乘积，使最新价与未复权价一致。
 */
public final class ForwardAdjustmentCalculator {

    private ForwardAdjustmentCalculator() {
    }

    /** 交易所除权参考价；分母 ≤0（成分非法）返回 null 表示无法推导。 */
    public static Double referencePrice(double prevClose,
                                        double dividend,
                                        double bonus,
                                        Double allotmentRatio,
                                        Double allotmentPrice) {
        double ar = allotmentRatio == null ? 0.0 : allotmentRatio;
        double ap = allotmentPrice == null ? 0.0 : allotmentPrice;
        double denom = 1.0 + bonus + ar;
        if (denom <= 0 || !(prevClose > 0)) {
            return null;
        }
        double x = (prevClose - dividend + ar * ap) / denom;
        return Math.floor(x * 100 + 0.5) / 100;   // half-up 2 位（交易所口径）
    }

    /** 单事件因子 = prevClose / ref；ref 不可推导或 ≤0 时返回 null（禁止造数）。 */
    public static Double eventFactor(double prevClose, AdjustmentEvent event) {
        Double ref = referencePrice(prevClose, event.dividendPerShare(), event.perShareBonus(),
                event.allotmentRatio(), event.allotmentPrice());
        if (ref == null || ref <= 0) {
            return null;
        }
        return prevClose / ref;
    }

    /** 前复权乘数（乘以 raw 得复权价）：date 之后所有事件因子的倒数累积。 */
    public static double forwardFactor(List<AdjustmentFactor> factors, LocalDate date) {
        double divide = 1.0;
        for (AdjustmentFactor f : factors) {
            if (f.tradeDate().isAfter(date)) {
                divide *= f.exFactor();
            }
        }
        return 1.0 / divide;
    }

    /** 对日K行应用前复权（按 symbol 分组取因子；无因子标的原样返回）。 */
    public static List<KlineRow> forwardAdjust(List<KlineRow> rows, List<AdjustmentFactor> factors) {
        Map<String, List<AdjustmentFactor>> bySymbol = new HashMap<>();
        for (AdjustmentFactor f : factors) {
            bySymbol.computeIfAbsent(f.symbol(), s -> new ArrayList<>()).add(f);
        }
        List<KlineRow> out = new ArrayList<>(rows.size());
        for (KlineRow row : rows) {
            List<AdjustmentFactor> symFactors = bySymbol.get(row.symbol());
            if (symFactors == null) {
                out.add(row);
                continue;
            }
            double k = forwardFactor(symFactors, row.date());
            out.add(new KlineRow(row.symbol(), row.date(),
                    row.open() * k, row.high() * k, row.low() * k, row.close() * k,
                    row.volume(), row.amount()));
        }
        return out;
    }

    /**
     * 分钟行读侧前复权投影（checkpoint §三十七；上游 minute_adjust 投影层对偶，
     * 事实层恒原始价——本仓 TickFlow 分钟拉取 adjust=none 硬编码，等价上游
     * .raw_basis 标记在位，无旧基准迁移面）：
     * <ul>
     *   <li>ratio = forwardFactor(因子, 行日) = cum(≤D)/total——与上游
     *       asof-join 口径逐位等价（同一数学式两种推进序）；</li>
     *   <li>价格四列与 amount 同乘（VWAP 与复权价同口径），<b>volume 不动</b>
     *       （同乘破坏成交量语义）；open 可空 → null 保留（禁止补零）；</li>
     *   <li>ratio=1 短路（当日/无事件行原样返回——上游盘中断路同语义）；</li>
     *   <li>factors 空（指数面/无事件标的）→ 原样返回恒等处理。</li>
     * </ul>
     */
    public static List<com.cosine.stock.domain.market.MinuteKlineRow> adjustMinuteRows(
            List<com.cosine.stock.domain.market.MinuteKlineRow> rows,
            List<AdjustmentFactor> factors) {
        if (rows.isEmpty() || factors.isEmpty()) {
            return rows;
        }
        Map<java.time.LocalDate, Double> ratioByDate = new HashMap<>();
        for (com.cosine.stock.domain.market.MinuteKlineRow r : rows) {
            ratioByDate.computeIfAbsent(r.datetime().toLocalDate(),
                    d -> forwardFactor(factors, d));
        }
        List<com.cosine.stock.domain.market.MinuteKlineRow> out = new ArrayList<>(rows.size());
        for (com.cosine.stock.domain.market.MinuteKlineRow r : rows) {
            double k = ratioByDate.get(r.datetime().toLocalDate());
            if (k == 1.0) {
                out.add(r);   // 短路：恒等行零拷贝
                continue;
            }
            out.add(new com.cosine.stock.domain.market.MinuteKlineRow(r.symbol(), r.datetime(),
                    r.open() == null ? null : r.open() * k,
                    r.high() * k, r.low() * k, r.close() * k,
                    r.volume(),
                    r.amount() == null ? null : r.amount() * k));
        }
        return out;
    }
}
