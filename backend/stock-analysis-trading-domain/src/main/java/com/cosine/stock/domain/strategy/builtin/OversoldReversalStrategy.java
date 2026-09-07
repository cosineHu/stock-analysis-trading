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
 * 超跌反转（TSP strategy/builtin/oversold_reversal.py 全量移植）。
 *
 * <p>语义：入场 = RSI14 &lt; rsi_max [use_rsi_filter] 且涨幅 &gt; min_change%
 * [use_change_filter] 且收盘站上 MA5 [require_above_ma5]；
 * 出场 = MA20 跌破交叉。
 *
 * <p>参数（META 默认）：use_rsi_filter=true、rsi_max=30.0（10~50）、
 * use_change_filter=true、min_change=1.0（0.5~5）、require_above_ma5=true。
 */
public final class OversoldReversalStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "oversold_reversal";
    }

    @Override
    public String name() {
        return "超跌反转";
    }

    @Override
    public String description() {
        return "RSI14 < 30超卖 + 涨幅 > 1% + 站上MA5, 超卖反转信号";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("use_rsi_filter", "启用RSI过滤", true),
                StrategyParam.floatParam("rsi_max", "RSI上限", 30.0, 10.0, 50.0, 1.0),
                StrategyParam.bool("use_change_filter", "启用涨幅过滤", true),
                StrategyParam.floatParam("min_change", "最低涨幅%", 1.0, 0.5, 5.0, 0.5),
                StrategyParam.bool("require_above_ma5", "要求收盘价在MA5上方", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("use_rsi_filter")) {
            entry &= F32.lt(window.rsi(14, 0), params.decimal("rsi_max"));
        }
        if (params.bool("use_change_filter")) {
            entry &= F32.gt(window.changePct(0), params.decimal("min_change") / 100.0);
        }
        if (params.bool("require_above_ma5")) {
            entry &= window.close(0) > window.ma5(0);
        }
        boolean exit = WindowFeatures.ma20BreakdownCross(window);
        return StrategySignal.of(entry, exit);
    }
}
