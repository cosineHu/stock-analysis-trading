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
 * 超跌反弹（TSP strategy/builtin/oversold_bounce.py 全量移植）。
 *
 * <p>语义：入场 = RSI14 &lt; rsi_max（超卖区）[use_rsi_filter] 且当日收阳
 * [require_bullish_candle] 且量比 ≥ vol_ratio_min [use_volume_filter]；
 * 出场 = MA20 跌破交叉。
 *
 * <p>参数（META 默认）：use_rsi_filter=true、rsi_max=30.0（10~50）、
 * require_bullish_candle=true、use_volume_filter=true、vol_ratio_min=1.2（0.5~5）。
 */
public final class OversoldBounceStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "oversold_bounce";
    }

    @Override
    public String name() {
        return "超跌反弹";
    }

    @Override
    public String description() {
        return "RSI14 < 30超卖区 + 当日收阳 + 放量, 抄底信号";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("use_rsi_filter", "启用RSI过滤", true),
                StrategyParam.floatParam("rsi_max", "RSI上限", 30.0, 10.0, 50.0, 1.0),
                StrategyParam.bool("require_bullish_candle", "要求收阳", true),
                StrategyParam.bool("use_volume_filter", "启用量比过滤", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 1.2, 0.5, 5.0, 0.1));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("use_rsi_filter")) {
            entry &= F32.lt(window.rsi(14, 0), params.decimal("rsi_max"));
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
