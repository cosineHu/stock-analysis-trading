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
 * 涨停基因活跃股（TSP strategy/builtin/active_limit_gene.py 全量移植）。
 *
 * <p>语义（无开关参数，条件恒启用）：入场 = 近 60 有效交易日涨停（连板计数 &gt;0）
 * 次数 ≥ min_limit_count 且当日涨幅 &lt; max_change_pct%（休整日而非情绪顶点）
 * 且量比 ≤ vol_ratio_max（缩量休整）；出场 = 60 日涨停计数回落到
 * min_limit_count − 1 以下（股性冷却）。
 *
 * <p>参数（META 默认）：min_limit_count=3（2~10）、vol_ratio_max=1.2（0.5~3）、
 * max_change_pct=7.0（3~15）。
 */
public final class ActiveLimitGeneStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "active_limit_gene";
    }

    @Override
    public String name() {
        return "涨停基因活跃股";
    }

    @Override
    public String description() {
        return "近60日涨停次数达标的活跃标的, 且当日未涨停、缩量休整 — 股性筛选池";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.intParam("min_limit_count", "近60日最少涨停次数", 3, 2, 10),
                StrategyParam.floatParam("vol_ratio_max", "当日量比上限 (休整)", 1.2, 0.5, 3.0, 0.1),
                StrategyParam.floatParam("max_change_pct", "当日涨幅上限% (排除涨停)", 7.0, 3.0, 15.0, 0.5));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        int minCount = params.integer("min_limit_count");
        double limitUpCount = WindowFeatures.limitUpCount(window, 60);
        boolean entry = limitUpCount >= minCount;
        entry &= F32.lt(window.changePct(0), params.decimal("max_change_pct") / 100.0);
        entry &= F32.le(window.volRatio5d(0), params.decimal("vol_ratio_max"));
        boolean exit = limitUpCount < minCount - 1;
        return StrategySignal.of(entry, exit);
    }
}
