package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;

/**
 * 连板股（TSP strategy/builtin/consecutive_limit_ups.py 全量移植）。
 *
 * <p>语义：入场 = 当日涨停锁板 [require_limit_up，market.limit_up_locked ⟵
 * signal_limit_up，与连板计数 &gt;0 逐行等价] 且连板数 ≥ min_boards
 * [use_boards_filter]；无出场通道（EXIT_SIGNALS 空）。
 *
 * <p>参数（META 默认）：require_limit_up=true、use_boards_filter=true、
 * min_boards=2（1~20）。
 */
public final class ConsecutiveLimitUpsStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "consecutive_limit_ups";
    }

    @Override
    public String name() {
        return "连板股";
    }

    @Override
    public String description() {
        return "当日涨停且连续涨停≥2天, 强势追涨";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_limit_up", "要求当日涨停", true),
                StrategyParam.bool("use_boards_filter", "启用连板数过滤", true),
                StrategyParam.intParam("min_boards", "最少连板数", 2, 1, 20));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("require_limit_up")) {
            entry &= window.limitUpLocked(0);
        }
        if (params.bool("use_boards_filter")) {
            entry &= window.consecutiveLimitUps(0) >= params.integer("min_boards");
        }
        return StrategySignal.entry(entry);
    }
}
