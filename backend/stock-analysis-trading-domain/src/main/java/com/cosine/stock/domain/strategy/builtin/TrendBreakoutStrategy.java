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
 * 趋势突破（TSP strategy/builtin/trend_breakout.py 全量移植）。
 *
 * <p>语义：入场 = 收盘在 MA60 上方 [require_above_ma60] 且收盘创 60 日收盘新高
 * （close ≥ high_60d——<b>收盘价</b>滚动最大值、含当日，等价于 close == max）
 * [require_n_day_high] 且量比 ≥ vol_ratio_min [use_volume_filter]；
 * 出场 = MA20 跌破交叉。
 *
 * <p>META.basic_filter（价格 5~200、流通市值 ≥ 20 亿、成交额 ≥ 1 亿、剔除 ST、
 * 上市 &gt; 60 日）为 TSP 管线在矩阵上的<b>资产级预过滤</b>（screener 票 07 接线），
 * 不属于逐日条件函数——本类只镜像 compute_signals 的条件语义。
 *
 * <p>参数（META 默认）：require_above_ma60=true、require_n_day_high=true、
 * use_volume_filter=true、vol_ratio_min=2.0（0.5~10）。
 */
public final class TrendBreakoutStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "trend_breakout";
    }

    @Override
    public String name() {
        return "趋势突破";
    }

    @Override
    public String description() {
        return "MA60上方 + 60日新高 + 量能 ≥ 2倍均量";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_above_ma60", "要求收盘价在MA60上方", true),
                StrategyParam.bool("require_n_day_high", "要求60日新高", true),
                StrategyParam.bool("use_volume_filter", "启用量比过滤", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 2.0, 0.5, 10.0, 0.1));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("require_above_ma60")) {
            entry &= window.close(0) > window.ma60(0);
        }
        if (params.bool("require_n_day_high")) {
            entry &= window.close(0) >= WindowFeatures.rollingCloseMax(window, 60);
        }
        if (params.bool("use_volume_filter")) {
            entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));
        }
        boolean exit = WindowFeatures.ma20BreakdownCross(window);
        return StrategySignal.of(entry, exit);
    }
}
