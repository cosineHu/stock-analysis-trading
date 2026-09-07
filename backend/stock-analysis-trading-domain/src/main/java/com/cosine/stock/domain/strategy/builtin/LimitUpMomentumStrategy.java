package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;

/**
 * 连板接力（TSP strategy/builtin/limit_up_momentum.py 全量移植）。
 *
 * <p>语义：入场 = 当日涨幅 &gt; min_change% [use_change_filter] 且连板数 ≥
 * min_boards [use_boards_filter]；无出场通道（EXIT_SIGNALS 空）。
 *
 * <p>参数（META 默认）：use_change_filter=true、min_change=5.0（2~15）、
 * use_boards_filter=true、min_boards=1（1~10）。
 */
public final class LimitUpMomentumStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "limit_up_momentum";
    }

    @Override
    public String name() {
        return "连板接力";
    }

    @Override
    public String description() {
        return "连板股 + 今日涨幅 > 5%, 连板接力追踪";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("use_change_filter", "启用涨幅过滤", true),
                StrategyParam.floatParam("min_change", "最低涨幅%", 5.0, 2.0, 15.0, 0.5),
                StrategyParam.bool("use_boards_filter", "启用连板数过滤", true),
                StrategyParam.intParam("min_boards", "最少连板", 1, 1, 10));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("use_change_filter")) {
            entry &= F32.gt(window.changePct(0), params.decimal("min_change") / 100.0);
        }
        if (params.bool("use_boards_filter")) {
            entry &= window.consecutiveLimitUps(0) >= params.integer("min_boards");
        }
        return StrategySignal.entry(entry);
    }
}
