package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.WindowFeatures;

import java.util.List;

/**
 * 逼近涨停（TSP strategy/builtin/near_limit_up.py 全量移植）。
 *
 * <p>语义：入场 = 涨幅 &gt; min_change% [use_change_filter] 且距涨停空间收缩：
 * change ≥ 生效涨跌幅 − limit_gap% [use_limit_gap_filter]（主板 10%−3%=7%，
 * 主板 ST 历史口径 5%−3%=2%，创业板/科创板 20%−3%=17%，北交所 30%−3%=27%——
 * 生效涨跌幅 = matrix price_limit_pct 字段，本侧以 {@link PriceLimits} 同口径
 * 产出，ST 判定取窗口标的名称）；出场 = MA20 跌破交叉。
 *
 * <p>参数（META 默认）：use_change_filter=true、min_change=7.0（3~15，step 1）、
 * use_limit_gap_filter=true、limit_gap=3.0（1~10，step 0.5）。
 */
public final class NearLimitUpStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "near_limit_up";
    }

    @Override
    public String name() {
        return "逼近涨停";
    }

    @Override
    public String description() {
        return "涨幅 > 7% 且距涨停 < 3%, 盘后选股";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("use_change_filter", "启用涨幅过滤", true),
                StrategyParam.floatParam("min_change", "最低涨幅%", 7.0, 3.0, 15.0, 1.0),
                StrategyParam.bool("use_limit_gap_filter", "启用距涨停空间过滤", true),
                StrategyParam.floatParam("limit_gap", "距涨停空间%", 3.0, 1.0, 10.0, 0.5));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double change = window.changePct(0);
        boolean entry = true;
        if (params.bool("use_change_filter")) {
            entry &= F32.gt(change, params.decimal("min_change") / 100.0);
        }
        if (params.bool("use_limit_gap_filter")) {
            double limitPct = PriceLimits.priceLimitPct(window.symbol(), window.latest().date(),
                    PriceLimits.isRiskWarningName(window.name()));
            // float32 镜像：price_limit_pct(float32) − gap%（标量弱提升 float32）
            double gapThreshold = F32.sub(F32.cast(limitPct),
                    F32.cast(params.decimal("limit_gap") / 100.0));
            entry &= F32.ge(change, gapThreshold);
        }
        boolean exit = WindowFeatures.ma20BreakdownCross(window);
        return StrategySignal.of(entry, exit);
    }
}
