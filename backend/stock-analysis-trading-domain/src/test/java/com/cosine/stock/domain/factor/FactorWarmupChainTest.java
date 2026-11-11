package com.cosine.stock.domain.factor;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 依赖链预热（registry.py {@code factor_warmup_bars} 对偶，TSP v0.3.35 回移）。
 *
 * <p>回归意义：旧口径「各引用因子声明值取 max」会把 {@code ma20_bias} 报成 1 根，
 * 前端据此显示「无预热」。本测试锁死链式口径的关键数值（与上游真跑逐值一致）。
 */
final class FactorWarmupChainTest {

    private final FactorRegistry registry = FactorRegistry.withBuiltinDefaults();

    @Test
    void derivedFactorAccumulatesInputWindow() {
        // ma20_bias 声明 1，但输入 ma20 需 20 根 → 真实预热 20
        assertThat(registry.warmupBarsOf("ma20_bias")).isEqualTo(20);
        assertThat(registry.warmupBarsOf("ma5_bias")).isEqualTo(5);
        assertThat(registry.warmupBarsOf("ma60_bias")).isEqualTo(60);
        assertThat(registry.warmupBarsOf("ema20_bias")).isEqualTo(20);
    }

    @Test
    void momentumSeriesCarryOwnWindow() {
        assertThat(registry.warmupBarsOf("momentum_5d")).isEqualTo(6);
        assertThat(registry.warmupBarsOf("momentum_10d")).isEqualTo(11);
        assertThat(registry.warmupBarsOf("momentum_60d")).isEqualTo(61);
    }

    @Test
    void oscillatorIndicatorHistory() {
        assertThat(registry.warmupBarsOf("rsi_14")).isEqualTo(15);
        assertThat(registry.warmupBarsOf("macd_hist")).isEqualTo(35);
        assertThat(registry.warmupBarsOf("atr_14")).isEqualTo(15);
        assertThat(registry.warmupBarsOf("vol_ratio_5d")).isEqualTo(6);
    }

    @Test
    void nestedDerivationTakesMaxOfInputs() {
        // boll_position 依赖 close/boll_lower/boll_upper，boll_* 各 20 → 20
        assertThat(registry.warmupBarsOf("boll_position")).isEqualTo(20);
        // atr_pct 依赖 atr_14(15) 与 close(1) → 15
        assertThat(registry.warmupBarsOf("atr_pct")).isEqualTo(15);
    }

    @Test
    void plainBaseColumnNeedsNoWarmup() {
        assertThat(registry.warmupBarsOf("close")).isEqualTo(1);
        assertThat(registry.warmupBarsOf("volume")).isEqualTo(1);
    }

    @Test
    void dslFormulaRecordsInputWindows() {
        CompiledFormula compiled = FactorDsl.compile("ts_sum(close, 5)", registry);
        assertThat(compiled.ok()).isTrue();
        assertThat(compiled.inputWindows()).containsEntry("close", 5);
        assertThat(compiled.warmupBars()).isEqualTo(6);   // 链式：close(1) + 5

        // 嵌套时序算子窗口累加：ts_mean(ts_sum(close, 5), 3) → close 需 8 → warmup 9
        //（旧「取 max」口径报 6——v0.3.35 修正点）
        CompiledFormula nested = FactorDsl.compile("ts_mean(ts_sum(close, 5), 3)", registry);
        assertThat(nested.ok()).isTrue();
        assertThat(nested.inputWindows()).containsEntry("close", 8);
        assertThat(nested.warmupBars()).isEqualTo(9);

        // 引用因子取链式预热：close + ma20_bias → 20（旧口径报 1）
        CompiledFormula refChain = FactorDsl.compile("close + ma20_bias", registry);
        assertThat(refChain.warmupBars()).isEqualTo(20);

        // 截面算子不改变根数
        CompiledFormula cross = FactorDsl.compile("rank(ts_sum(close, 20))", registry);
        assertThat(cross.inputWindows()).containsEntry("close", 20);
        assertThat(cross.warmupBars()).isEqualTo(21);
    }

    @Test
    void customSpecCarriesInputWindowsIntoWarmupChain() {
        FactorRegistry local = FactorRegistry.withBuiltinDefaults();
        CompiledFormula compiled = FactorDsl.compile("ts_sum(close, 30)", local);
        FactorSpec spec = new FactorSpec("uf_probe", "探针", "自定义", "ts_sum(close, 30)",
                FactorSpec.Kind.CUSTOM, 1, compiled.dependencies(), compiled.warmupBars(),
                false, FactorSpec.PitSource.NONE, FactorSpec.ALL_ASSETS, true,
                FactorSpec.DIRECTION_NONE, FactorSpec.UNIT_NONE, FactorSpec.STABILITY_STABLE,
                "ts_sum(close, 30)", FactorSpec.LANG_DSL, compiled.inputWindows(), 1);
        local.register(spec);
        assertThat(local.warmupBarsOf("uf_probe")).isEqualTo(31);

        // 引用该自定义因子的公式再叠加一层窗口 → 沿链继续累加
        CompiledFormula outer = FactorDsl.compile("ts_mean(uf_probe, 5)", local);
        FactorSpec outerSpec = new FactorSpec("uf_outer", "外层", "自定义",
                "ts_mean(uf_probe, 5)", FactorSpec.Kind.CUSTOM, 1, outer.dependencies(),
                outer.warmupBars(), false, FactorSpec.PitSource.NONE, FactorSpec.ALL_ASSETS,
                true, FactorSpec.DIRECTION_NONE, FactorSpec.UNIT_NONE,
                FactorSpec.STABILITY_STABLE, "ts_mean(uf_probe, 5)", FactorSpec.LANG_DSL,
                outer.inputWindows(), 1);
        local.register(outerSpec);
        assertThat(local.warmupBarsOf("uf_outer")).isEqualTo(36);
    }

    @Test
    void calculationOrderIsTopological() {
        List<String> order = registry.calculationOrder(List.of("ma20_bias"));
        assertThat(order).containsExactly("close", "ma20", "ma20_bias");
        // 多根输入时按 id 字典序遍历（与 registry.py sorted(fids) 一致）
        List<String> multi = registry.calculationOrder(List.of("ma5_bias", "ma20_bias"));
        assertThat(multi.indexOf("ma20")).isLessThan(multi.indexOf("ma20_bias"));
        assertThat(multi.indexOf("ma5")).isLessThan(multi.indexOf("ma5_bias"));
    }

    @Test
    void batchWarmupIsWorstCase() {
        assertThat(registry.warmupBarsOf(List.of("close", "ma60_bias", "rsi_6"))).isEqualTo(60);
    }

    @Test
    void compatibilityConstructorLeavesWindowsEmpty() {
        FactorSpec plain = new FactorSpec("x1", "旧式", "组", "f", FactorSpec.Kind.VIRTUAL, 1,
                Set.of("close"), 1, false, FactorSpec.PitSource.NONE, FactorSpec.ALL_ASSETS,
                true, FactorSpec.DIRECTION_NONE, FactorSpec.UNIT_NONE,
                FactorSpec.STABILITY_STABLE, "close", FactorSpec.LANG_DSL);
        assertThat(plain.inputWindows()).isEmpty();
        assertThat(plain.inputs()).containsExactly("close");
        assertThat(plain.declaredWarmup()).isEqualTo(1);
    }

    @Test
    void inputWindowsMapIsImmutableCopy() {
        FactorSpec spec = new FactorSpec("x2", "窗口", "组", "f", FactorSpec.Kind.CUSTOM, 1,
                Set.of("close"), 6, false, FactorSpec.PitSource.NONE, FactorSpec.ALL_ASSETS,
                true, FactorSpec.DIRECTION_NONE, FactorSpec.UNIT_NONE,
                FactorSpec.STABILITY_STABLE, "f", FactorSpec.LANG_DSL, Map.of("close", 5), 1);
        assertThat(spec.inputWindows()).containsExactly(Map.entry("close", 5));
    }
}
