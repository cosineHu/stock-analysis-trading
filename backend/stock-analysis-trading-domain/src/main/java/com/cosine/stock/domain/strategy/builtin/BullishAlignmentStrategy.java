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
 * 均线多头（TSP strategy/builtin/bullish_alignment.py 全量移植）。
 *
 * <p>语义：入场 = 均线多头排列 MA5&gt;MA10&gt;MA20&gt;MA60 [require_ma_alignment]
 * 且 20 日动量为正（momentum_20d &gt; 0）[require_positive_momentum]；
 * 出场 = MA5/MA20 死叉 或 MA20 跌破交叉。
 *
 * <p>参数（META 默认）：require_ma_alignment=true、require_positive_momentum=true。
 */
public final class BullishAlignmentStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "bullish_alignment";
    }

    @Override
    public String name() {
        return "均线多头";
    }

    @Override
    public String description() {
        return "MA5>MA10>MA20>MA60多头排列 + 短期动量为正";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_ma_alignment", "要求均线多头排列", true),
                StrategyParam.bool("require_positive_momentum", "要求20日动量为正", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double ma5 = window.ma5(0);
        double ma10 = window.ma10(0);
        double ma20 = window.ma20(0);
        double ma60 = window.ma60(0);
        boolean entry = true;
        if (params.bool("require_ma_alignment")) {
            entry &= (ma5 > ma10) && (ma10 > ma20) && (ma20 > ma60);
        }
        if (params.bool("require_positive_momentum")) {
            entry &= F32.gt(WindowFeatures.momentum(window, 20), 0.0);
        }
        boolean maDead = (ma5 < ma20) && (window.ma5(1) >= window.ma20(1));
        boolean ma20Breakdown = (window.close(0) < ma20)
                && (window.close(1) >= window.ma20(1));
        return StrategySignal.of(entry, maDead | ma20Breakdown);
    }
}
