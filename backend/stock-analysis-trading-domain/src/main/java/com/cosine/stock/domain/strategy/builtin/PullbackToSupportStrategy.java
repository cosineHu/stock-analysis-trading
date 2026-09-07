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
 * 缩量回踩（TSP strategy/builtin/pullback_to_support.py 全量移植）。
 *
 * <p>语义：入场 = 价格在 MA20 附近 ±ma_proximity（<b>小数口径，不做 /100</b>——
 * 默认 0.02 即 ±2%，与 pullback_ma20_bounce 的百分数口径不同）
 * [use_ma20_proximity] 且量比 &lt; vol_ratio_max（缩量）[use_volume_filter] 且收盘
 * 在 MA60 上方 [require_above_ma60] 且 20 日动量为正 [require_positive_momentum]；
 * 出场 = MA20 跌破交叉。
 *
 * <p>参数（META 默认）：use_ma20_proximity=true、ma_proximity=0.02（0.01~0.05，
 * step 0.005）、use_volume_filter=true、vol_ratio_max=0.8（0.2~1.5）、
 * require_above_ma60=true、require_positive_momentum=true。
 */
public final class PullbackToSupportStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "pullback_to_support";
    }

    @Override
    public String name() {
        return "缩量回踩";
    }

    @Override
    public String description() {
        return "回踩MA20附近 + 缩量 + 中期趋势向上";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("use_ma20_proximity", "启用MA20附近过滤", true),
                StrategyParam.floatParam("ma_proximity", "均线偏离度", 0.02, 0.01, 0.05, 0.005),
                StrategyParam.bool("use_volume_filter", "启用缩量过滤", true),
                StrategyParam.floatParam("vol_ratio_max", "最大量比", 0.8, 0.2, 1.5, 0.1),
                StrategyParam.bool("require_above_ma60", "要求收盘价在MA60上方", true),
                StrategyParam.bool("require_positive_momentum", "要求20日动量为正", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double ma20 = window.ma20(0);
        boolean entry = true;
        if (params.bool("use_ma20_proximity")) {
            double proximity = params.decimal("ma_proximity");
            // float32 镜像：ma20(float32) × (1 ± p)（标量弱提升 float32）
            double lower = F32.mul(ma20, F32.cast(1.0 - proximity));
            double upper = F32.mul(ma20, F32.cast(1.0 + proximity));
            entry &= window.close(0) > lower && window.close(0) < upper;
        }
        if (params.bool("use_volume_filter")) {
            entry &= F32.lt(window.volRatio5d(0), params.decimal("vol_ratio_max"));
        }
        if (params.bool("require_above_ma60")) {
            entry &= window.close(0) > window.ma60(0);
        }
        if (params.bool("require_positive_momentum")) {
            entry &= F32.gt(WindowFeatures.momentum(window, 20), 0.0);
        }
        boolean exit = WindowFeatures.ma20BreakdownCross(window);
        return StrategySignal.of(entry, exit);
    }
}
