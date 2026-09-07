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
 * 新低反转（TSP strategy/builtin/n_day_low_reversal.py 全量移植）。
 *
 * <p>语义：入场 = 收盘触及 60 日收盘新低（close ≤ low_60d，<b>收盘价</b>滚动
 * 最小值、含当日）[require_n_day_low] 且当日收阳（close &gt; open）
 * [require_bullish_candle] 且量比 ≥ vol_ratio_min [use_volume_filter]；
 * 出场 = MA20 跌破交叉。
 *
 * <p>参数（META 默认）：require_n_day_low=true、require_bullish_candle=true、
 * use_volume_filter=true、vol_ratio_min=1.5（0.5~5）。
 */
public final class NDayLowReversalStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "n_day_low_reversal";
    }

    @Override
    public String name() {
        return "新低反转";
    }

    @Override
    public String description() {
        return "触及60日新低后当日收阳放量, 反转信号";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_n_day_low", "要求60日新低", true),
                StrategyParam.bool("require_bullish_candle", "要求收阳", true),
                StrategyParam.bool("use_volume_filter", "启用量比过滤", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 1.5, 0.5, 5.0, 0.1));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("require_n_day_low")) {
            entry &= window.close(0) <= WindowFeatures.rollingCloseMin(window, 60);
        }
        if (params.bool("require_bullish_candle")) {
            entry &= window.close(0) > window.open(0);
        }
        if (params.bool("use_volume_filter")) {
            entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));
        }
        boolean exit = WindowFeatures.ma20BreakdownCross(window);
        return StrategySignal.of(entry, exit);
    }
}
