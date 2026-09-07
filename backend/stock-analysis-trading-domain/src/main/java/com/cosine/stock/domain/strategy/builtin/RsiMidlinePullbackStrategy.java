package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.WindowFeatures;

import java.util.List;

/**
 * RSI 中轴回踩（TSP strategy/builtin/rsi_midline_pullback.py 全量移植）。
 *
 * <p>语义：入场 = 收盘在 MA60 上方（趋势前提）且当日 RSI(rsi_period) 落在
 * [mid_low, mid_high] 中轴区间，且近 5 日（不含今日）出现过 RSI &gt; mid_high+5
 * （强势记忆、回踩而非走坏；shift 越界项比较为假，与 numpy NaN 比较一致）；
 * 出场 = 收盘跌破 MA20。
 *
 * <p>参数（META 默认）：rsi_period=14（6~24，step 2）、mid_low=45.0（30~55）、
 * mid_high=60.0（45~70）。
 *
 * <p>限制（记录）：RSI 取指标族预计算窗口 6/14/24（TSP matrix 可即时算任意
 * rsi_N）；rsi_period 不在 {6,14,24} 时 fail-closed 抛出。
 */
public final class RsiMidlinePullbackStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "rsi_midline_pullback";
    }

    @Override
    public String name() {
        return "RSI 中轴回踩";
    }

    @Override
    public String description() {
        return "多头趋势 (MA60 上方) 中 RSI 回落至 50 中轴区间企稳, 强势股低吸";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.intParam("rsi_period", "RSI 周期", 14, 6, 24),
                StrategyParam.floatParam("mid_low", "中轴区间下沿", 45.0, 30.0, 55.0, 1.0),
                StrategyParam.floatParam("mid_high", "中轴区间上沿", 60.0, 45.0, 70.0, 1.0));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        int period = params.integer("rsi_period");
        double rsi = window.rsi(period, 0);
        double low = params.decimal("mid_low");
        double high = params.decimal("mid_high");

        boolean entry = window.close(0) > window.ma60(0);
        entry &= F32.ge(rsi, low) && F32.le(rsi, high);

        // 近 5 日强势记忆（shift 越界项比较为假，与 numpy NaN 比较一致）
        boolean wasStrong = F32.gt(window.rsi(period, 1), high + 5);
        for (int k = 2; k <= 5; k++) {
            wasStrong |= F32.gt(window.rsi(period, k), high + 5);
        }
        entry &= wasStrong;

        boolean exit = window.close(0) < window.ma20(0);
        return StrategySignal.of(entry, exit);
    }
}
