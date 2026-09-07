package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.WindowFeatures;

import java.util.List;

/**
 * MACD 零下回升（TSP strategy/builtin/macd_below_zero_revival.py 全量移植）。
 *
 * <p>语义：阶段新低 = 收盘 ≤ 前 low_window 日（不含今日）的最低收盘——
 * .py 用 np.fmin 链式累积（忽略 NaN，<b>部分可得即部分最小</b>）；入场 = 新低 且
 * DIF &lt; 0（零轴下方）且 DIF &gt; revive_days 前的 DIF（动能拒绝新低并抬升）；
 * 出场 = DIF 上穿零轴（dif &gt; 0 且昨 dif ≤ 0）。
 *
 * <p>参数（META 默认）：low_window=20（10~60，step 5）、revive_days=10（5~20）。
 */
public final class MacdBelowZeroRevivalStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "macd_below_zero_revival";
    }

    @Override
    public String name() {
        return "MACD 零下回升";
    }

    @Override
    public String description() {
        return "股价创阶段新低而 MACD DIF 拒绝新低并回升 (底背离简化), 零轴下方动能修复";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.intParam("low_window", "新低回看天数", 20, 10, 60),
                StrategyParam.intParam("revive_days", "DIF 回升对比天数", 10, 5, 20));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        int win = Math.max(5, params.integer("low_window"));
        int revive = Math.max(3, params.integer("revive_days"));
        double dif = window.macdDif(0);

        // 阶段新低: 今日收盘 <= 前 win 日 (不含今日) 的最低收盘（fmin 部分语义）
        double priorMin = WindowFeatures.minOverPriorCloses(window, win);
        boolean newLow = window.close(0) <= priorMin;

        boolean entry = newLow && F32.lt(dif, 0.0) && F32.gt(dif, window.macdDif(revive));
        boolean exit = F32.gt(dif, 0.0) && F32.le(window.macdDif(1), 0.0);
        return StrategySignal.of(entry, exit);
    }
}
