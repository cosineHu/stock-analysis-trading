package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;

/**
 * 均线回踩反弹（TSP strategy/builtin/pullback_ma20_bounce.py 全量移植）。
 *
 * <p>语义：入场 = 价格在 MA20 附近 ±ma_proximity%（偏离度百分数口径）
 * [use_ma20_proximity] 且 MA5&gt;MA20&gt;MA60 多头排列 [require_ma_alignment]
 * 且当日上涨（change_pct &gt; 0）[require_positive_change]；
 * 出场 = MA20 跌破交叉 或 MA5/MA20 死叉。
 *
 * <p>参数（META 默认）：use_ma20_proximity=true、ma_proximity=2.0（0.5~5，%/100）、
 * require_ma_alignment=true、require_positive_change=true。
 */
public final class PullbackMa20BounceStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "pullback_ma20_bounce";
    }

    @Override
    public String name() {
        return "均线回踩反弹";
    }

    @Override
    public String description() {
        return "价格在MA20附近(±2%)且MA5>MA20>MA60多头排列, 回踩买入";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("use_ma20_proximity", "启用MA20附近过滤", true),
                StrategyParam.floatParam("ma_proximity", "MA偏离度%", 2.0, 0.5, 5.0, 0.5),
                StrategyParam.bool("require_ma_alignment", "要求MA5>MA20>MA60", true),
                StrategyParam.bool("require_positive_change", "要求当日上涨", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double ma5 = window.ma5(0);
        double ma20 = window.ma20(0);
        double ma60 = window.ma60(0);
        boolean entry = true;
        if (params.bool("use_ma20_proximity")) {
            double proximity = params.decimal("ma_proximity") / 100.0;
            // float32 镜像：ma20(float32) × (1 ± p)（标量弱提升 float32）
            double lower = F32.mul(ma20, F32.cast(1.0 - proximity));
            double upper = F32.mul(ma20, F32.cast(1.0 + proximity));
            entry &= window.close(0) > lower && window.close(0) < upper;
        }
        if (params.bool("require_ma_alignment")) {
            entry &= (ma5 > ma20) && (ma20 > ma60);
        }
        if (params.bool("require_positive_change")) {
            entry &= F32.gt(window.changePct(0), 0.0);
        }
        boolean ma20Breakdown = (window.close(0) < ma20) && (window.close(1) >= window.ma20(1));
        boolean maDead = (ma5 < ma20) && (window.ma5(1) >= window.ma20(1));
        return StrategySignal.of(entry, ma20Breakdown | maDead);
    }
}
