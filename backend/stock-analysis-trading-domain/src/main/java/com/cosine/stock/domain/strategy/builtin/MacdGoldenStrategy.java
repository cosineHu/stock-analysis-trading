package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.F32;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.util.List;

/**
 * MACD 金叉放量（TSP strategy/builtin/macd_golden.py 全量移植）。
 *
 * <p>语义：<b>策略内自算 MACD</b>（.py 以 valid_ewm_adjust_false 从收盘递推
 * ——ema12/ema26 span 闭式 α=2/(N+1)，种子 = 首个有效收盘，停牌日不推进；
 * 窗口仅含有效 bar → 窗口首 bar 即种子，逐 bar 递推等价），dif = ema12 − ema26，
 * dea = dif 的 EMA9（种子 = dif₀）。金叉 = dif&gt;dea 且昨 dif≤昨 dea；
 * 死叉 = dif&lt;dea 且昨 dif≥昨 dea。
 * 入场 = 金叉 [require_macd_golden] 且量比 ≥ vol_ratio_min [use_volume_filter]；
 * 出场 = 死叉。
 *
 * <p>参数（META 默认）：require_macd_golden=true、use_volume_filter=true、
 * vol_ratio_min=1.5（0.5~5，step 0.1）。
 */
public final class MacdGoldenStrategy implements BuiltinStrategy {

    private static final double ALPHA_12 = 2.0 / 13.0;
    private static final double ALPHA_26 = 2.0 / 27.0;
    private static final double ALPHA_DEA = 2.0 / 10.0;

    @Override
    public String id() {
        return "macd_golden";
    }

    @Override
    public String name() {
        return "MACD 金叉放量";
    }

    @Override
    public String description() {
        return "MACD金叉当日 + 量能放大";
    }

    @Override
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.bool("require_macd_golden", "要求MACD金叉", true),
                StrategyParam.bool("use_volume_filter", "启用量比过滤", true),
                StrategyParam.floatParam("vol_ratio_min", "最低量比", 1.5, 0.5, 5.0, 0.1));
    }

    @Override
    public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
        int n = window.size();
        if (n == 0) {
            return StrategySignal.none();
        }
        // dif[t] = float32(ema12) − float32(ema26)（单遍递推，种子 = 窗口首收盘；
        // EMA 为 double state、逐格 float32 落盘——valid_ewm_adjust_false 内核镜像）
        double[] dif = new double[n];
        double ema12 = Double.NaN;
        double ema26 = Double.NaN;
        for (int i = 0; i < n; i++) {
            double close = window.close(n - 1 - i);
            ema12 = Double.isNaN(ema12) ? close : (1 - ALPHA_12) * ema12 + ALPHA_12 * close;
            ema26 = Double.isNaN(ema26) ? close : (1 - ALPHA_26) * ema26 + ALPHA_26 * close;
            dif[i] = F32.sub(F32.cast(ema12), F32.cast(ema26));
        }
        // dea[t] = dif 的 EMA9（种子 = dif[0]，逐格 float32 落盘）
        double[] dea = new double[n];
        double state = Double.NaN;
        for (int i = 0; i < n; i++) {
            state = Double.isNaN(state) ? dif[i] : (1 - ALPHA_DEA) * state + ALPHA_DEA * dif[i];
            dea[i] = F32.cast(state);
        }

        double todayDif = dif[n - 1];
        double todayDea = dea[n - 1];
        double prevDif = n >= 2 ? dif[n - 2] : Double.NaN;
        double prevDea = n >= 2 ? dea[n - 2] : Double.NaN;

        boolean golden = F32.gt(todayDif, todayDea) && F32.le(prevDif, prevDea);
        boolean dead = F32.lt(todayDif, todayDea) && F32.ge(prevDif, prevDea);

        boolean entry = params.bool("require_macd_golden") ? golden : true;
        if (params.bool("use_volume_filter")) {
            entry &= F32.ge(window.volRatio5d(0), params.decimal("vol_ratio_min"));
        }
        return StrategySignal.of(entry, dead);
    }
}
