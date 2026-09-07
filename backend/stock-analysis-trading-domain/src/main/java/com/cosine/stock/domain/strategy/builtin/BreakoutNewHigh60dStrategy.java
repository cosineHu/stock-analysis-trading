package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.WindowFeatures;

import java.util.List;

/**
 * 放量创 60 日新高（TSP strategy/builtin/breakout_new_high_60d.py 全量移植）。
 *
 * <p>语义：入场 = 收盘突破「昨日及以前的 60 日最高收盘」（prior_high =
 * shift(high_60d, 1)——high_60d 是<b>收盘价</b>滚动最大值而非最高价）且当日涨幅
 * ≥ min_change_pct [硬条件] 且量比 ≥ vol_ratio_min [require_volume]；
 * 出场 = 收盘跌破 MA20。
 *
 * <p>参数（META 默认）：require_volume=true、vol_ratio_min=1.3（0.5~5）、
 * min_change_pct=2.0（0~10，step 0.5）。
 */
public final class BreakoutNewHigh60dStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "breakout_new_high_60d";
    }

    @Override
    public String name() {
        return "放量创60日新高";
    }

    @Override
    public String description() {
        return "收盘突破前60日最高价, 量比配合, 趋势强度确认";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_volume", "要求量比配合", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 1.3, 0.5, 5.0, 0.1),
                StrategyParam.floatParam("min_change_pct", "最低当日涨幅%", 2.0, 0.0, 10.0, 0.5));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        // 昨日及以前的 60 日最高收盘（shift(high_60d, 1)）
        double priorHigh = WindowFeatures.priorRollingCloseMax(window, 60);
        boolean entry = window.close(0) > priorHigh;
        entry &= F32.ge(window.changePct(0), params.decimal("min_change_pct") / 100.0);
        if (params.bool("require_volume")) {
            entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));
        }
        boolean exit = window.close(0) < window.ma20(0);
        return StrategySignal.of(entry, exit);
    }
}
