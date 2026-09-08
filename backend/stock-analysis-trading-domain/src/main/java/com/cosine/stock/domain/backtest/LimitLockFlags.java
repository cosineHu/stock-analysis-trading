package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.market.PriceLimits;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 涨跌停锁标志现算（移植 TSP matrix.py {@code _limit_lock_matrices} 撮合消费面）。
 *
 * <p>口径（与 TSP 逐条对齐）：
 * <ul>
 *   <li><b>参考价</b>：同一标的<b>上一根有行情行</b>的收盘（停牌缺口行不占位——
 *       TSP 仅在 present 格推进 previous_raw）；首行无参考 → 无信号；</li>
 *   <li><b>生效涨跌幅</b>：{@link PriceLimits#priceLimitPct}（主板 10% / 创业板+科创板
 *       20% / 北交所 30%；主板 ST 名称 {@link PriceLimits#isRiskWarningName} 在
 *       2026-07-06 前取 5% 历史口径）；</li>
 *   <li><b>涨跌停价</b>：{@link PriceLimits#limitPrice}（整数分半进位，与 TSP
 *       numpy_limit_price 同式）；</li>
 *   <li><b>触板判定</b>：close ≥ 涨停价 − {@value #TOUCH_TOLERANCE}（或 ≤ 跌停价 +
 *       容差）——TSP {@code - 0.005} 容差，与 {@code LimitStreakCalculator} 同值。</li>
 * </ul>
 *
 * <p><b>裁量（声明）</b>：输入价格序列须为<b>未复权</b>收盘（交易所触板口径——
 * TSP 用 raw_close 判触板）。<b>除权日参考价切换未移植（票 03 接线前必须收敛）</b>：
 * TSP 在 close/raw_close 复权比跳变 &gt; 1e-6 时把参考价切为前复权昨收（matrix.py
 * L2185-2210），本面板边界只携带单价格序列——除权日（复权比跳变）参考价取未复权
 * 昨收会产生<b>虚假触跌停锁 → 引擎误挂 pending_exit</b>；票 03 接真实 enriched 数据时
 * 须以 close+raw_close 双序列移植该口径（enriched 15 列已两者俱备）。另：最后一行用
 * instruments 最新权威涨跌停价覆盖（latest_limits）后续票接线；行存在但价格 NaN 时
 * 保留上一有效价（TSP 会写 NaN 污染次日参考，本仓取保守值并锁定于单测）。
 * 等价性由 testfix BacktestLimitLockEquivalenceTest 以 fixture 锁标志逐格锁定。
 *
 * @param limitUp     逐行涨停锁标志（与输入行序对齐；访问器返回快照拷贝）
 * @param limitDown   逐行跌停锁标志（同上）
 */
public record LimitLockFlags(boolean[] limitUp, boolean[] limitDown) {

    /** 触板容差（元；TSP _limit_lock_matrices / pipeline 同值）。 */
    public static final double TOUCH_TOLERANCE = 0.005;

    /** 数组快照（防御性拷贝——内部数组不得经访问器外泄可变引用）。 */
    @Override
    public boolean[] limitUp() {
        return limitUp.clone();
    }

    /** 数组快照（防御性拷贝，同 {@link #limitUp()}）。 */
    @Override
    public boolean[] limitDown() {
        return limitDown.clone();
    }

    /**
     * 长表行集现算（行序任意——按 symbol 分组、组内按 date 升序推进）。
     *
     * @param symbols 逐行标的（thscode 规范形）
     * @param dates   逐行交易日
     * @param closes  逐行未复权收盘（NaN/≤0 视为无效，两侧都不产信号）
     * @param names   逐行标的名称（ST 风险警示判定来源；null 视为非 ST）
     */
    public static LimitLockFlags compute(List<String> symbols, List<LocalDate> dates,
                                         double[] closes, List<String> names) {
        int rowCount = symbols.size();
        if (dates.size() != rowCount || closes.length != rowCount || names.size() != rowCount) {
            throw new IllegalArgumentException("lock flag inputs must be row-aligned: "
                    + rowCount + " symbols, " + dates.size() + " dates, "
                    + closes.length + " closes, " + names.size() + " names");
        }
        boolean[] up = new boolean[rowCount];
        boolean[] down = new boolean[rowCount];

        // symbol → 组内行号（按 date 升序；同日重复行保持输入序，由矩阵构建期另行拒重）
        Map<String, List<Integer>> rowsBySymbol = new TreeMap<>();
        for (int row = 0; row < rowCount; row++) {
            rowsBySymbol.computeIfAbsent(symbols.get(row), k -> new ArrayList<>()).add(row);
        }
        for (List<Integer> rows : rowsBySymbol.values()) {
            rows.sort((a, b) -> dates.get(a).compareTo(dates.get(b)));
            Double prevClose = null;
            for (int row : rows) {
                double close = closes[row];
                if (prevClose != null && prevClose > 0 && Double.isFinite(close) && close > 0) {
                    double pct = PriceLimits.priceLimitPct(symbols.get(row), dates.get(row),
                            PriceLimits.isRiskWarningName(names.get(row)));
                    up[row] = close >= PriceLimits.limitPrice(prevClose, pct, true) - TOUCH_TOLERANCE;
                    down[row] = close <= PriceLimits.limitPrice(prevClose, pct, false) + TOUCH_TOLERANCE;
                }
                prevClose = Double.isFinite(close) ? close : prevClose;
            }
        }
        return new LimitLockFlags(up, down);
    }
}
