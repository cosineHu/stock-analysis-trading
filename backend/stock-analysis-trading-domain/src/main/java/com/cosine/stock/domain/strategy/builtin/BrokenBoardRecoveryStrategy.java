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
 * 断板反包（TSP strategy/builtin/broken_board_recovery.py 全量移植）。
 *
 * <p>语义（条件三选均开 = 默认）：入场 = 当日涨停锁板 [require_limit_up] 且
 * 量比 ≥ vol_ratio_min [use_volume_filter] 且涨幅 &gt; change_pct_min（小数）
 * [use_change_filter]；出场 = MA20 跌破交叉（收盘 &lt; MA20 且昨收 ≥ 昨 MA20）。
 * 注意 .py 描述文案提「连板≥2 后断板反包」但 compute_signals 并未编码连板史
 * 条件——本移植忠实于代码而非文案。
 *
 * <p>参数（META 默认）：require_limit_up=true、use_volume_filter=true、
 * vol_ratio_min=1.5（0.5~5）、use_change_filter=true、
 * change_pct_min=0.03（0.01~0.10，step 0.01，小数非百分数）。
 */
public final class BrokenBoardRecoveryStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "broken_board_recovery";
    }

    @Override
    public String name() {
        return "断板反包";
    }

    @Override
    public String description() {
        return "连板≥2后断板1-2天, 出现放量反包信号";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_limit_up", "要求当日涨停", true),
                StrategyParam.bool("use_volume_filter", "启用量比过滤", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 1.5, 0.5, 5.0, 0.1),
                StrategyParam.bool("use_change_filter", "启用涨幅过滤", true),
                StrategyParam.floatParam("change_pct_min", "最低涨幅", 0.03, 0.01, 0.10, 0.01));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        boolean entry = true;
        if (params.bool("require_limit_up")) {
            entry &= window.limitUpLocked(0);
        }
        if (params.bool("use_volume_filter")) {
            entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));
        }
        if (params.bool("use_change_filter")) {
            entry &= F32.gt(window.changePct(0), params.decimal("change_pct_min"));
        }
        boolean exit = WindowFeatures.ma20BreakdownCross(window);
        return StrategySignal.of(entry, exit);
    }
}
