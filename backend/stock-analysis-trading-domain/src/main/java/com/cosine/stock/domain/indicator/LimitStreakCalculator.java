package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 连板/连跌计数器（票 M2-02 上收为 domain 纯类；testfix 票01 golden 测试原推导去重至此）。
 *
 * <p>口径 = TSP pipeline.compute_limit_signals 的读取侧镜像
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline b8303417f）：
 * <ul>
 *   <li>昨参考价：复权比（前复权因子）相对前日变化 &gt; {@value #ADJ_RATIO_CHANGE_EPS}
 *       即除权日，用<b>除权参考价 = 前复权昨收 ÷ 当日复权比</b>
 *       （= prev_raw × F(prev)/F(today)，交易所口径还原），否则用原始昨收
 *       （避免复权浮点噪声误判触板）；</li>
 *   <li>生效涨跌幅：{@link PriceLimits#priceLimitPct}（主板 10% / 创业板+科创板 20% /
 *       北交所 30%；主板 ST 2026-07-06 前 5% 历史口径；创业板 2020-08-24 前回溯 10%）；</li>
 *   <li>无涨跌幅日：注册制新股上市初期窗口（{@link PriceLimits#isNoLimitDay}，
 *       listing_date + symbol 内日期序号精确门控）——信号一律不成立且计数清零
 *       （上游 _is_limit_up 中间 null → 中断连板组 + 落列终值 0）；</li>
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

    /** 全量推导（单 symbol，行序即推进序；调用方保证按 date 升序；无上市日 → 无涨跌幅窗口不适用）。 */
    public static List<LimitStreak> streaks(List<KlineRow> rawRows,
                                            List<AdjustmentFactor> factors,
                                            boolean riskWarning) {
        return streaks(rawRows, factors, riskWarning, null);
    }

    /**
     * 全量推导（含注册制新股无涨跌幅窗口判定）。
     *
     * @param listingDate 上市日（instruments 维表；null = 不适用，窗口判定全跳过——
     *                    上游 no_limit_window_days(None) = 0 同语义）
     */
    public static List<LimitStreak> streaks(List<KlineRow> rawRows,
                                            List<AdjustmentFactor> factors,
                                            boolean riskWarning,
                                            LocalDate listingDate) {
        List<LimitStreak> out = new ArrayList<>(rawRows.size());
        State state = newState();
        for (int i = 0; i < rawRows.size(); i++) {
            KlineRow row = rawRows.get(i);
            // day_rank = symbol 内日期升序序号（上市首日 = 1；上游 _day_rank 同语义）
            Integer dayRank = listingDate == null ? null : i + 1;
            boolean noPriceLimit = PriceLimits.isNoLimitDay(row.symbol(), listingDate,
                    row.date(), dayRank);
            out.add(append(state, row, factors, riskWarning, noPriceLimit));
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
        return append(state, rawRow, factors, riskWarning, false);
    }

    /**
     * 追加一行未复权行情（无涨跌幅窗口判定由调用方先行完成）。
     *
     * @param noPriceLimit 该日处于上市初期无涨跌幅窗口 → 两侧信号一律不成立，
     *                     计数产出 null 并中断连板组（上游 {@code .then(None)} 语义）
     */
    public static LimitStreak append(State state, KlineRow rawRow,
                                     List<AdjustmentFactor> factors, boolean riskWarning,
                                     boolean noPriceLimit) {
        Decision d = decide(state, rawRow, factors, riskWarning, noPriceLimit);
        state.upStreak = d.signalUp() ? state.upStreak + 1 : 0;
        state.downStreak = d.signalDown() ? state.downStreak + 1 : 0;
        state.prevRawClose = rawRow.close();
        state.prevFactor = d.kToday();
        return new LimitStreak(state.upStreak, state.downStreak);
    }

    /**
     * 全量信号行推导（M53，TSP compute_limit_signals 读取侧镜像的列产出扩展）：
     * 判定价（±0.005 容差烘焙，见 {@link LimitSignalRow}）+ 四信号 + 连板计数，
     * 与 {@link #streaks} 同一次 walk 同一参考价逻辑——落盘计数与信号列同源，
     * 不可能漂移。rawRows 与 adjustedRows 按下标逐行同日对齐（调用方保证）；
     * adjustedRows 仅用于翘板的 close &gt; open（前复权）比较。
     */
    public static List<LimitSignalRow> signalRows(List<KlineRow> rawRows,
                                                  List<KlineRow> adjustedRows,
                                                  List<AdjustmentFactor> factors,
                                                  boolean riskWarning,
                                                  LocalDate listingDate) {
        if (rawRows.size() != adjustedRows.size()) {
            throw new IllegalArgumentException("raw/adjusted rows must be aligned: "
                    + rawRows.size() + " vs " + adjustedRows.size());
        }
        List<LimitSignalRow> out = new ArrayList<>(rawRows.size());
        State state = newState();
        for (int i = 0; i < rawRows.size(); i++) {
            KlineRow raw = rawRows.get(i);
            Integer dayRank = listingDate == null ? null : i + 1;
            boolean noPriceLimit = PriceLimits.isNoLimitDay(raw.symbol(), listingDate,
                    raw.date(), dayRank);
            Decision d = decide(state, raw, factors, riskWarning, noPriceLimit);
            state.upStreak = d.signalUp() ? state.upStreak + 1 : 0;
            state.downStreak = d.signalDown() ? state.downStreak + 1 : 0;
            state.prevRawClose = raw.close();
            state.prevFactor = d.kToday();
            // 判定价列 = 生效价 ∓ 0.005 容差（上游 limit_up_price/limit_down_price 列同式）
            Double upPrice = d.limitUp() == null ? null : d.limitUp() - TOUCH_TOLERANCE;
            Double downPrice = d.limitDown() == null ? null : d.limitDown() + TOUCH_TOLERANCE;
            KlineRow adj = adjustedRows.get(i);
            out.add(new LimitSignalRow(upPrice, downPrice,
                    upPrice != null && raw.close() > 0 && raw.close() >= upPrice,
                    downPrice != null && raw.close() > 0 && raw.close() <= downPrice,
                    upPrice != null && raw.high() > 0 && raw.close() < upPrice
                            && raw.high() >= upPrice,
                    downPrice != null && raw.low() > 0 && raw.close() > downPrice
                            && raw.low() <= downPrice && adj.close() > adj.open(),
                    state.upStreak, state.downStreak));
        }
        return out;
    }

    /** decide 产出：当日复权因子 + 判定价（不可判定为 null）+ 触板布尔。 */
    private record Decision(double kToday, Double limitUp, Double limitDown,
                            boolean signalUp, boolean signalDown) {
    }

    /**
     * 单行判定（append/signalRows 共用的唯一参考价逻辑）：无涨跌幅日 / 首行无昨收 /
     * 参考价或收盘非正 → null 判定价 + 双信号 false（计数随之清零）。
     */
    private static Decision decide(State state, KlineRow rawRow,
                                   List<AdjustmentFactor> factors, boolean riskWarning,
                                   boolean noPriceLimit) {
        double kToday = ForwardAdjustmentCalculator.forwardFactor(factors, rawRow.date());
        if (noPriceLimit || state.prevRawClose == null) {
            return new Decision(kToday, null, null, false, false);
        }
        // 除权日（复权比跳变）参考价 = 前复权昨收还原到当日口径
        //（prev_qfq / 当日复权比 = prev_raw × F(prev)/F(today) = 交易所除权参考价）；
        // 常态取原始昨收。直接拿前复权昨收当参考价会把限价压低
        // F(prev)/F(today) 倍——窗口后还有更晚除权事件时误判触板（TSP 修复口径）。
        double safeK = Double.isFinite(kToday) && kToday > 0 ? kToday : 1.0;
        double prevRef = Math.abs(kToday - state.prevFactor) > ADJ_RATIO_CHANGE_EPS
                ? state.prevRawClose * state.prevFactor / safeK
                : state.prevRawClose;
        if (!(prevRef > 0 && rawRow.close() > 0)) {
            return new Decision(kToday, null, null, false, false);
        }
        double pct = PriceLimits.priceLimitPct(rawRow.symbol(), rawRow.date(), riskWarning);
        double limitUp = PriceLimits.limitPrice(prevRef, pct, true);
        double limitDown = PriceLimits.limitPrice(prevRef, pct, false);
        boolean signalUp = rawRow.close() >= limitUp - TOUCH_TOLERANCE;
        boolean signalDown = rawRow.close() <= limitDown + TOUCH_TOLERANCE;
        return new Decision(kToday, limitUp, limitDown, signalUp, signalDown);
    }
}
