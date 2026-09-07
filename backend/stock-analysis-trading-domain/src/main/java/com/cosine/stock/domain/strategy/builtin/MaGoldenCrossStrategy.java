package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;

/**
 * MA 金叉（TSP strategy/builtin/ma_golden_cross.py 全量移植）。
 *
 * <p>语义（镜像 compute_signals）：金叉 = MA5 上穿 MA20（今 ma5&gt;ma20 且昨
 * ma5≤ma20）；入场 = 金叉 [require_ma_golden] 且量比 ≥ vol_ratio_min
 * [use_volume_filter] 且收盘在 MA60 上方 [require_above_ma60]；
 * 出场 = 死叉（ma5&lt;ma20 且昨 ma5≥ma20）。
 *
 * <p>参数（META 默认）：require_ma_golden=true、use_volume_filter=true、
 * vol_ratio_min=1.2（0.5~5，step 0.1）、require_above_ma60=true。
 */
public final class MaGoldenCrossStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "ma_golden_cross";
    }

    @Override
    public String name() {
        return "MA 金叉";
    }

    @Override
    public String description() {
        return "MA5上穿MA20当日触发, 量能配合";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_ma_golden", "要求MA5上穿MA20", true),
                StrategyParam.bool("use_volume_filter", "启用量比过滤", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 1.2, 0.5, 5.0, 0.1),
                StrategyParam.bool("require_above_ma60", "要求收盘价在MA60上方", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double ma5 = window.ma5(0);
        double ma20 = window.ma20(0);
        boolean golden = ma5 > ma20 && window.ma5(1) <= window.ma20(1);
        boolean dead = ma5 < ma20 && window.ma5(1) >= window.ma20(1);

        boolean entry = true;
        if (params.bool("require_ma_golden")) {
            entry &= golden;
        }
        if (params.bool("use_volume_filter")) {
            entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));
        }
        if (params.bool("require_above_ma60")) {
            entry &= window.close(0) > window.ma60(0);
        }
        return StrategySignal.of(entry, dead);
    }
}
