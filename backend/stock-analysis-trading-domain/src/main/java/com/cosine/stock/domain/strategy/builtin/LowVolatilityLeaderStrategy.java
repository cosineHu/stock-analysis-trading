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
 * 低波动龙头（TSP strategy/builtin/low_volatility_leader.py 全量移植）。
 *
 * <p>语义：入场 = 20 日动量为正 [require_positive_momentum] 且 20 日年化波动率
 * （日收益样本 std ddof=1 × √252）&lt; vol_max [use_volatility_filter] 且收盘在
 * MA20 上方 [require_above_ma20]；出场 = MA20 跌破交叉。
 *
 * <p>参数（META 默认）：require_positive_momentum=true、use_volatility_filter=true、
 * vol_max=0.30（0.05~1.0，step 0.01）、require_above_ma20=true。
 */
public final class LowVolatilityLeaderStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "low_volatility_leader";
    }

    @Override
    public String name() {
        return "低波动龙头";
    }

    @Override
    public String description() {
        return "20日动量为正 + 年化波动 < 30% + MA20上方";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_positive_momentum", "要求20日动量为正", true),
                StrategyParam.bool("use_volatility_filter", "启用波动率过滤", true),
                StrategyParam.floatParam("vol_max", "最大年化波动", 0.30, 0.05, 1.0, 0.01),
                StrategyParam.bool("require_above_ma20", "要求收盘价在MA20上方", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double ma20 = window.ma20(0);
        boolean entry = true;
        if (params.bool("require_positive_momentum")) {
            entry &= F32.gt(WindowFeatures.momentum(window, 20), 0.0);
        }
        if (params.bool("use_volatility_filter")) {
            entry &= F32.lt(WindowFeatures.annualVol20(window), params.decimal("vol_max"));
        }
        if (params.bool("require_above_ma20")) {
            entry &= window.close(0) > ma20;
        }
        boolean exit = (window.close(0) < ma20) && (window.close(1) >= window.ma20(1));
        return StrategySignal.of(entry, exit);
    }
}
