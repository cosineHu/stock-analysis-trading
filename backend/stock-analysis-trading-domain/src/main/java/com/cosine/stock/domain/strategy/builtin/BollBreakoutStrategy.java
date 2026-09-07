package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;

/**
 * 布林突破（TSP strategy/builtin/boll_breakout.py 全量移植）。
 *
 * <p>语义：入场 = 收盘突破布林上轨（close &gt; boll_upper）
 * [require_boll_breakout] 且量比 ≥ vol_ratio_min [use_volume_filter]；
 * 出场 = 收盘跌破布林下轨（close &lt; boll_lower）。
 *
 * <p>参数（META 默认）：require_boll_breakout=true、use_volume_filter=true、
 * vol_ratio_min=1.5（0.5~5，step 0.1）。
 */
public final class BollBreakoutStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "boll_breakout";
    }

    @Override
    public String name() {
        return "布林突破";
    }

    @Override
    public String description() {
        return "突破布林上轨 + 放量, 强势加速信号";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_boll_breakout", "要求突破布林上轨", true),
                StrategyParam.bool("use_volume_filter", "启用量比过滤", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 1.5, 0.5, 5.0, 0.1));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("require_boll_breakout")) {
            entry &= window.close(0) > window.bollUpper(0);
        }
        if (params.bool("use_volume_filter")) {
            entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));
        }
        boolean exit = window.close(0) < window.bollLower(0);
        return StrategySignal.of(entry, exit);
    }
}
