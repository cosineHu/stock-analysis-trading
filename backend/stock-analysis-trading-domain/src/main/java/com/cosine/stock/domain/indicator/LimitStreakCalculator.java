package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;

import java.util.ArrayList;
import java.util.List;

/**
 * 连板/连跌计数器（票 M2-02 上收为 domain 纯类；testfix 票01 golden 测试原推导去重至此）。
 *
 * <p>口径 = TSP pipeline.compute_limit_signals 的读取侧镜像
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline e9359c4fa77e）：
 * <ul>
 *   <li>昨参考价：复权比（前复权因子）相对前日变化 &gt; {@value #ADJ_RATIO_CHANGE_EPS}
 *       即除权日，用「前复权昨收」（交易所除权参考价语义），否则用原始昨收
 *       （避免复权浮点噪声误判触板）；</li>
 *   <li>生效涨跌幅：{@link PriceLimits#priceLimitPct}（主板 10% / 创业板+科创板 20% /
 *       北交所 30%；主板 ST 2026-07-06 前 5% 历史口径）；</li>
 *   <li>触板判定：close ≥ 涨停价 − {@value #TOUCH_TOLERANCE}
 *       （或 ≤ 跌停价 + 容差），整数分半进位涨停价（{@link PriceLimits#limitPrice}）；</li>
 *   <li>计数推进：触板 +1，未触板清零（TSP cum_sum 分组技巧的标量等价形式）；
 *       首行无昨收、昨收 ≤0 或 close ≤0 不计信号。</li>
 * </ul>
 *
 * <p>输入为<b>未复权</b>行情（raw close 判触板——交易所口径），因子仅用于除权日判定。
 * 增量语义：{@link #newState()} 建态后逐行 {@link #append}，与全量
 * {@link #streaks} 逐位相等（不变量测试锁定）。
 */
public final class LimitStreakCalculator {

    /** TSP compute_limit_signals 的触板容差（元）。 */
    public static final double TOUCH_TOLERANCE = 0.005;
    /** 除权日判定阈值：复权比日间变化绝对值超过此值视为除权。 */
    public static final double ADJ_RATIO_CHANGE_EPS = 1e-6;

    private LimitStreakCalculator() {
    }

    /** 全量推导（单 symbol，行序即推进序；调用方保证按 date 升序）。 */
    public static List<LimitStreak> streaks(List<KlineRow> rawRows,
                                            List<AdjustmentFactor> factors,
                                            boolean riskWarning) {
        List<LimitStreak> out = new ArrayList<>(rawRows.size());
        State state = newState();
        for (KlineRow row : rawRows) {
            out.add(append(state, row, factors, riskWarning));
        }
        return out;
    }

    /** 增量状态（单 symbol）：前日原始收盘、前日前复权因子、两侧计数。 */
    public static final class State {
        private Double prevRawClose;
        private double prevFactor = 1.0;
        private int upStreak;
        private int downStreak;
    }

    /** 新建（冷启动）增量状态。 */
    public static State newState() {
        return new State();
    }

    /** 追加一行未复权行情，推进计数并产出该日连板/连跌。 */
    public static LimitStreak append(State state, KlineRow rawRow,
                                     List<AdjustmentFactor> factors, boolean riskWarning) {
        double kToday = ForwardAdjustmentCalculator.forwardFactor(factors, rawRow.date());
        boolean signalUp = false;
        boolean signalDown = false;
        if (state.prevRawClose != null) {
            // 除权日（复权比跳变）用前复权昨收作参考价，否则原始昨收
            double prevRef = Math.abs(kToday - state.prevFactor) > ADJ_RATIO_CHANGE_EPS
                    ? state.prevRawClose * state.prevFactor
                    : state.prevRawClose;
            if (prevRef > 0 && rawRow.close() > 0) {
                double pct = PriceLimits.priceLimitPct(rawRow.symbol(), rawRow.date(), riskWarning);
                double limitUp = PriceLimits.limitPrice(prevRef, pct, true);
                double limitDown = PriceLimits.limitPrice(prevRef, pct, false);
                signalUp = rawRow.close() >= limitUp - TOUCH_TOLERANCE;
                signalDown = rawRow.close() <= limitDown + TOUCH_TOLERANCE;
            }
        }
        state.upStreak = signalUp ? state.upStreak + 1 : 0;
        state.downStreak = signalDown ? state.downStreak + 1 : 0;
        state.prevRawClose = rawRow.close();
        state.prevFactor = kToday;
        return new LimitStreak(state.upStreak, state.downStreak);
    }
}
