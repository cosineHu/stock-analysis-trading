package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;

/**
 * 量价齐升（TSP strategy/builtin/volume_price_surge.py 全量移植）。
 *
 * <p>语义：突破 = 收盘上穿 MA20（close&gt;ma20 且昨收 ≤ 昨 ma20）；跌破 = 收盘下穿
 * MA20。入场 = 突破 [require_ma20_breakout] 且量比 ≥ vol_ratio_min
 * [use_volume_filter] 且收阳（close &gt; open）[require_bullish_candle]；
 * 出场 = 跌破。
 *
 * <p>参数（META 默认）：require_ma20_breakout=true、use_volume_filter=true、
 * vol_ratio_min=2.0（0.5~10）、require_bullish_candle=true。
 */
public final class VolumePriceSurgeStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "volume_price_surge";
    }

    @Override
    public String name() {
        return "量价齐升";
    }

    @Override
    public String description() {
        return "突破MA20 + 放量 + 收阳";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_ma20_breakout", "要求突破MA20", true),
                StrategyParam.bool("use_volume_filter", "启用量比过滤", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 2.0, 0.5, 10.0, 0.1),
                StrategyParam.bool("require_bullish_candle", "要求收阳", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double ma20 = window.ma20(0);
        boolean breakout = (window.close(0) > ma20) && (window.close(1) <= window.ma20(1));
        boolean breakdown = (window.close(0) < ma20) && (window.close(1) >= window.ma20(1));
        boolean entry = true;
        if (params.bool("require_ma20_breakout")) {
            entry &= breakout;
        }
        if (params.bool("use_volume_filter")) {
            entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));
        }
        if (params.bool("require_bullish_candle")) {
            entry &= window.close(0) > window.open(0);
        }
        return StrategySignal.of(entry, breakdown);
    }
}
