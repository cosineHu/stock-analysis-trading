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
 * 长下影反击（TSP strategy/builtin/long_lower_shadow_reversal.py 全量移植）。
 *
 * <p>语义：下影长度 shadow_pct = (min(open,close) − low) / prev_close × 100。
 * 入场 = shadow_pct ≥ shadow_pct_min 且 5 日动量 ≤ drop_pct_max%（近 5 日超跌）
 * 且量比 ≥ 1.2（承接需有量，硬编码）且 [require_recovery] 收盘位于当日振幅上半部
 * （close_position ≥ 0.5——长下影反击常为低开回拉，用位置而非阴阳判定收复力度）；
 * 出场 = 收盘跌破 MA5。
 *
 * <p>参数（META 默认）：shadow_pct_min=3.0（1~10）、drop_pct_max=-5.0（-30~0）、
 * require_recovery=true。
 */
public final class LongLowerShadowReversalStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "long_lower_shadow_reversal";
    }

    @Override
    public String name() {
        return "长下影反击";
    }

    @Override
    public String description() {
        return "近5日超跌后收长下影线且收盘收复实体, 下方承接强势的反转信号";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.floatParam("shadow_pct_min", "下影线最低长度% (相对昨收)", 3.0, 1.0, 10.0, 0.5),
                StrategyParam.floatParam("drop_pct_max", "近5日累计跌幅下限% (负值)", -5.0, -30.0, 0.0, 1.0),
                StrategyParam.bool("require_recovery", "要求收盘收复上半区", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double prevClose = window.close(1);
        double bodyBottom = Math.min(window.open(0), window.close(0));
        // float32 算术镜像：(body − low) / prev_close × 100
        double shadowPct = F32.mul(F32.div(F32.sub(bodyBottom, window.low(0)), prevClose), 100.0);

        boolean entry = F32.ge(shadowPct, params.decimal("shadow_pct_min"));
        entry &= F32.le(WindowFeatures.momentum(window, 5), params.decimal("drop_pct_max") / 100.0);
        entry &= F32.ge(window.volRatio5d(0), 1.2);   // 承接需有量
        if (params.bool("require_recovery")) {
            entry &= F32.ge(WindowFeatures.closePosition(window.latest()), 0.5);
        }
        boolean exit = window.close(0) < window.ma5(0);
        return StrategySignal.of(entry, exit);
    }
}
