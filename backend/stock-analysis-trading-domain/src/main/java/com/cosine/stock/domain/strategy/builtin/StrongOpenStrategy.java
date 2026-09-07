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
 * 强势高开（TSP strategy/builtin/strong_open.py 全量移植）。
 *
 * <p>语义：入场 = 高开 &gt; min_open_gap%（open &gt; 昨收 × (1 + gap)）
 * [use_open_gap_filter] 且收盘高于开盘 [require_close_above_open] 且涨幅 &gt;
 * min_change% [use_change_filter]；出场 = MA20 跌破交叉。
 *
 * <p>参数（META 默认）：use_open_gap_filter=true、min_open_gap=3.0（1~10）、
 * require_close_above_open=true、use_change_filter=true、min_change=3.0（1~10）。
 */
public final class StrongOpenStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "strong_open";
    }

    @Override
    public String name() {
        return "强势高开";
    }

    @Override
    public String description() {
        return "高开 > 3% 且收盘高于开盘价, 集合竞价强势";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("use_open_gap_filter", "启用高开过滤", true),
                StrategyParam.floatParam("min_open_gap", "最低高开%", 3.0, 1.0, 10.0, 0.5),
                StrategyParam.bool("require_close_above_open", "要求收盘高于开盘", true),
                StrategyParam.bool("use_change_filter", "启用涨幅过滤", true),
                StrategyParam.floatParam("min_change", "最低涨幅%", 3.0, 1.0, 10.0, 0.5));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("use_open_gap_filter")) {
            // float32 镜像：prev_close(float32) × (1 + gap%)（标量弱提升 float32）
            double gapReference = F32.mul(window.close(1),
                    F32.cast(1.0 + params.decimal("min_open_gap") / 100.0));
            entry &= window.open(0) > gapReference;
        }
        if (params.bool("require_close_above_open")) {
            entry &= window.close(0) > window.open(0);
        }
        if (params.bool("use_change_filter")) {
            entry &= F32.gt(window.changePct(0), params.decimal("min_change") / 100.0);
        }
        boolean exit = WindowFeatures.ma20BreakdownCross(window);
        return StrategySignal.of(entry, exit);
    }
}
