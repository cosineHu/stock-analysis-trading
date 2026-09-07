package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;

/**
 * 均线粘合突破（TSP strategy/builtin/ma_convergence_breakout.py 全量移植）。
 *
 * <p>语义：带宽 spread = |max(ma5,ma10,ma20) − min(ma5,ma10,ma20)| / ma20 × 100
 * （np.maximum/minimum 传播 NaN——头部窗口不足 → spread NaN → tight 假）。
 * 粘合 = 近 squeeze_days 日（含昨日、<b>不含今日</b>）带宽持续 ≤ spread_pct_max；
 * 入场 = 粘合成立且收盘站上三线上方（close &gt; band_top）且涨幅 ≥
 * min_change_pct 且 [require_volume] 量比 ≥ 1.2（硬编码）；
 * 出场 = 收盘跌破 MA10。
 *
 * <p>参数（META 默认）：spread_pct_max=2.5（0.5~8）、squeeze_days=5（3~15）、
 * min_change_pct=2.0（0~10）、require_volume=true。
 */
public final class MaConvergenceBreakoutStrategy implements BuiltinStrategy {

    @Override
    public String id() {
        return "ma_convergence_breakout";
    }

    @Override
    public String name() {
        return "均线粘合突破";
    }

    @Override
    public String description() {
        return "MA5/10/20 粘合收敛后放量突破, 挤压释放的变盘启动点";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.floatParam("spread_pct_max", "粘合带宽上限% (三线极差/MA20)", 2.5, 0.5, 8.0, 0.5),
                StrategyParam.intParam("squeeze_days", "粘合持续天数", 5, 3, 15),
                StrategyParam.floatParam("min_change_pct", "突破日最低涨幅%", 2.0, 0.0, 10.0, 0.5),
                StrategyParam.bool("require_volume", "要求量比配合", true));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        double ma5 = window.ma5(0);
        double ma10 = window.ma10(0);
        double ma20 = window.ma20(0);
        double bandTop = Math.max(Math.max(ma5, ma10), ma20);
        double bandBottom = Math.min(Math.min(ma5, ma10), ma20);
        // float32 算术镜像：|band_top − band_bot| / ma20 × 100
        double spread = F32.mul(F32.div(Math.abs(F32.sub(bandTop, bandBottom)), ma20), 100.0);

        int days = Math.max(2, params.integer("squeeze_days"));
        // 粘合（近 days 日、不含今日）。TSP 的 shift(tight,k) 头部越界为 NaN、
        // astype(bool) 后为真；但此时 band_top 仍为 NaN（ma20 窗口 20 &gt; days 上限
        // 15）→ close &gt; band_top 恒假 → entry 同为假——「越界按假」与其最终
        // 入场布尔逐格等价。
        boolean squeeze = tightAt(window, 1, params);
        for (int k = 2; k <= days; k++) {
            squeeze &= tightAt(window, k, params);
        }

        boolean entry = squeeze && window.close(0) > bandTop;
        entry &= F32.ge(window.changePct(0), params.decimal("min_change_pct") / 100.0);
        if (params.bool("require_volume")) {
            entry &= F32.ge(window.volRatio5d(0), 1.2);
        }
        boolean exit = window.close(0) < window.ma10(0);
        return StrategySignal.of(entry, exit);
    }

    /** barsAgo 根之前的带宽粘合布尔（越界/ma 空 → 假，见类内注释）。 */
    private boolean tightAt(StrategyWindow window, int barsAgo, StrategyParams params) {
        double ma5 = window.ma5(barsAgo);
        double ma10 = window.ma10(barsAgo);
        double ma20 = window.ma20(barsAgo);
        if (Double.isNaN(ma5) || Double.isNaN(ma10) || Double.isNaN(ma20)) {
            return false;
        }
        double top = Math.max(Math.max(ma5, ma10), ma20);
        double bottom = Math.min(Math.min(ma5, ma10), ma20);
        double spread = F32.mul(F32.div(Math.abs(F32.sub(top, bottom)), ma20), 100.0);
        return F32.le(spread, params.decimal("spread_pct_max"));
    }
}
