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
 * 平台整理突破（TSP strategy/builtin/platform_consolidation_breakout.py 全量移植）。
 *
 * <p>语义：平台区间 = 前 platform_days 日（不含今日）的最高价最大 / 最低价最小
 * （.py 用 np.fmax/fmin 链式累积——忽略 NaN，<b>部分可得即部分极值</b>，非全窗
 * 滚动）；区间振幅 range_pct = (prior_high − prior_low) / close × 100。
 * 入场 = 振幅 ≤ range_pct_max（窄幅横盘）且收盘突破平台上沿（close &gt; prior_high）
 * 且量比 ≥ vol_ratio_min；出场 = 收盘跌破 MA20。
 *
 * <p>参数（META 默认）：platform_days=10（5~30）、range_pct_max=8.0（3~20）、
 * vol_ratio_min=1.5（1~5）。
 */
public final class PlatformConsolidationBreakoutStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "platform_consolidation_breakout";
    }

    @Override
    public String name() {
        return "平台整理突破";
    }

    @Override
    public String description() {
        return "近N日窄幅横盘 (振幅收敛) 后放量突破平台上沿, 蓄势变盘";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.intParam("platform_days", "平台天数", 10, 5, 30),
                StrategyParam.floatParam("range_pct_max", "平台振幅上限%", 8.0, 3.0, 20.0, 0.5),
                StrategyParam.floatParam("vol_ratio_min", "突破日最低量比", 1.5, 1.0, 5.0, 0.1));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        int days = Math.max(4, params.integer("platform_days"));
        double priorHigh = WindowFeatures.maxOverPriorHighs(window, days);
        double priorLow = WindowFeatures.minOverPriorLows(window, days);
        // float32 算术镜像：(prior_high − prior_low) / close × 100
        double rangePct = F32.mul(
                F32.div(F32.sub(priorHigh, priorLow), window.close(0)), 100.0);

        boolean entry = F32.le(rangePct, params.decimal("range_pct_max"));
        entry &= window.close(0) > priorHigh;
        entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));

        boolean exit = window.close(0) < window.ma20(0);
        return StrategySignal.of(entry, exit);
    }
}
