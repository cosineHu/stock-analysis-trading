package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedList;

/**
 * 总览窗口统计的精简计算器（M129，纯 domain 无 Spring）：只算
 * {@code high_60d / low_60d / vol_ratio_5d} 三列，供 /api/overview/market 的
 * 新高/新低家数与量比族使用。
 *
 * <p><b>为什么不直接用 {@link DerivedIndicatorCalculator} +
 * {@link TrendBasicIndicatorCalculator}</b>：那两个族级计算器在每次 append 里
 * 顺带算 5 条 EMA 递推、5 条动量、年化波动（20 行 ddof=1）、5 条均线、amplitude
 * ——总览只要三列，却要付全族成本。120 分区 × 5558 标的实测：全族 2.2 s，
 * 精简版见 {@code MarketWindowStatsExe} 的耗时注记。
 *
 * <p><b>口径必须与两族逐位一致</b>（由
 * {@code OverviewWindowCalculatorTest#matchesFullFamilies} 对拍锁定）：
 * <ul>
 *   <li>high60d/low60d：<b>前复权 close</b>（非 high/low 价）的 60 行滚动极值，
 *       <b>含当日</b>；行数 &lt; 60 → null（{@code DerivedIndicatorCalculator}
 *       同式）；</li>
 *   <li>volRatio5d：今日 volume ÷ <b>前 5 行</b>均量（不含当日）；前置不足 5 行、
 *       任一分量为 null（未披露）、或分母 ≤ 0 → null
 *       （{@code TrendBasicIndicatorCalculator} 同式）。</li>
 * </ul>
 * 输入须为前复权、已停牌过滤的行，按 date 升序逐行 append。
 */
public final class OverviewWindowCalculator {

    /** 收盘滚动窗口（= DerivedIndicatorCalculator.MAX_CLOSE_WINDOW）。 */
    public static final int CLOSE_WINDOW = 60;
    /** 量比前置窗口（= TrendBasicIndicatorState.VOL_WINDOW）。 */
    public static final int VOL_WINDOW = 5;

    private OverviewWindowCalculator() {
    }

    /** 单日三列；null = 窗口不足/未披露（不补零）。 */
    public record Stats(Double high60d, Double low60d, Double volRatio5d) {
    }

    /** 增量状态（单 symbol）：60 收盘窗 + 5 量窗（量窗容纳 null=未披露）。 */
    public static final class State {
        private final Deque<Double> closeWindow = new ArrayDeque<>(CLOSE_WINDOW);
        private final Deque<Double> volumeWindow = new LinkedList<>();

        private State() {
        }

        private void push(double close, Double volume) {
            closeWindow.addLast(close);
            if (closeWindow.size() > CLOSE_WINDOW) {
                closeWindow.removeFirst();
            }
            volumeWindow.addLast(volume);
            if (volumeWindow.size() > VOL_WINDOW) {
                volumeWindow.removeFirst();
            }
        }

        /** 前 VOL_WINDOW 行均量（push 前调用）；不足或含 null → null。 */
        private Double meanVolume() {
            if (volumeWindow.size() < VOL_WINDOW) {
                return null;
            }
            double sum = 0;
            for (Double v : volumeWindow) {
                if (v == null) {
                    return null;
                }
                sum += v;
            }
            return sum / volumeWindow.size();
        }

        private Double extremeClose(boolean isMax) {
            if (closeWindow.size() < CLOSE_WINDOW) {
                return null;
            }
            double extreme = isMax ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            for (double v : closeWindow) {
                extreme = isMax ? Math.max(extreme, v) : Math.min(extreme, v);
            }
            return Double.isFinite(extreme) ? extreme : null;
        }
    }

    /** 新建（冷启动）增量状态。 */
    public static State newState() {
        return new State();
    }

    /** 追加一行（前复权、已停牌过滤、按 date 升序）并产出该行三列。 */
    public static Stats append(State state, KlineRow adjustedRow) {
        Double prevVolMean = state.meanVolume();
        Double volRatio = null;
        if (adjustedRow.volume() != null && prevVolMean != null && prevVolMean > 0) {
            double ratio = adjustedRow.volume() / prevVolMean;
            volRatio = Double.isFinite(ratio) ? ratio : null;
        }
        state.push(adjustedRow.close(), adjustedRow.volume());
        return new Stats(state.extremeClose(true), state.extremeClose(false), volRatio);
    }
}
