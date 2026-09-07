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
 * 高换手拉升（TSP strategy/builtin/high_turnover_surge.py 全量移植）。
 *
 * <p>语义：入场 = 换手率 &gt; min_turnover%（enriched turnover_rate 存储列，
 * 百分数口径）[use_turnover_filter] 且涨幅 &gt; min_change%
 * [use_change_filter]；出场 = MA20 跌破交叉。
 *
 * <p>参数（META 默认）：use_turnover_filter=true、min_turnover=5.0（1~20）、
 * use_change_filter=true、min_change=3.0（1~10）。
 */
public final class HighTurnoverSurgeStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "high_turnover_surge";
    }

    @Override
    public String name() {
        return "高换手拉升";
    }

    @Override
    public String description() {
        return "换手率 > 5% 且涨幅 > 3%, 资金活跃";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("use_turnover_filter", "启用换手率过滤", true),
                StrategyParam.floatParam("min_turnover", "最低换手率%", 5.0, 1.0, 20.0, 0.5),
                StrategyParam.bool("use_change_filter", "启用涨幅过滤", true),
                StrategyParam.floatParam("min_change", "最低涨幅%", 3.0, 1.0, 10.0, 0.5));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("use_turnover_filter")) {
            entry &= F32.gt(window.turnoverRate(0), params.decimal("min_turnover"));
        }
        if (params.bool("use_change_filter")) {
            entry &= F32.gt(window.changePct(0), params.decimal("min_change") / 100.0);
        }
        boolean exit = WindowFeatures.ma20BreakdownCross(window);
        return StrategySignal.of(entry, exit);
    }
}
