package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.factor.FactorDsl;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.TestBars;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 注册因子作截面评分因子（TSP v0.3.35 {@code matrix.py _registered_matrix_feature} 回移）。
 *
 * <p>回归意义：此前的 {@code feature()} 只认约 25 个硬编码内置列名，用户自定义
 * （uf_）/复合（cf_）/虚拟因子一律 {@code unsupported factor} fail-closed——上游补了
 * 「注册因子可作为评分因子」的能力。本测试锁三件事：
 * <ol>
 *   <li>内置列路径结果不变（回归护栏）；</li>
 *   <li>自定义因子（经 DSL 物化）可评分，且与「语义等价的内置列」给出<b>同分</b>
 *       ——实证两条路径口径一致（F32/NaN/截面归一化）；</li>
 *   <li>复合因子（成员加权）同样可用；未知因子仍 fail-closed（不静默当 0）。</li>
 * </ol>
 */
final class RegisteredFactorScoringTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private static final String A = "000001.SZ";
    private static final String B = "000651.SZ";
    private static final String C = "600519.SH";

    /** 21 根线性渐涨 bar：close[n]/close[0] − 1 = target。 */
    private static StrategyWindow window(String symbol, double target) {
        var bars = new ArrayList<StrategyBar>();
        for (int i = 0; i <= 20; i++) {
            bars.add(TestBars.bar(symbol, D0.plusDays(i)).close(100.0 * (1 + target * i / 20.0))
                    .build());
        }
        return TestBars.window(symbol, bars);
    }

    private static List<StrategyWindow> windows() {
        // 动量 20% / 10% / 0% → 截面归一化 1.0 / 0.5 / 0.0
        return List.of(window(A, 10.0), window(B, 0.0), window(C, 20.0));
    }

    private static Map<String, Object> params(String factor) {
        Map<String, Object> scoring = new LinkedHashMap<>();
        scoring.put(factor, 1.0);
        Map<String, Object> raw = new HashMap<>();
        raw.put("entry_score", 0.0);
        raw.put("exit_score", 0.0);
        raw.put("top_rank", 20);
        raw.put("scoring", scoring);
        raw.put("directions", Map.of());
        return raw;
    }

    private static List<Double> scoresOf(FactorRankResearchStrategy strategy, String factor) {
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), params(factor));
        List<StrategySignal> signals = strategy.evaluateCrossSection(windows(), p);
        return signals.stream().map(s -> s.score() == null ? Double.NaN : s.score()).toList();
    }

    /** 注册表 + 一个 DSL 自定义因子（语义等价 momentum_20d）。 */
    private static FactorRegistry registryWithCustom(String id, String formula) {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        var compiled = FactorDsl.compile(formula, registry);
        assertThat(compiled.ok()).as("公式编译: %s", formula).isTrue();
        registry.register(new FactorSpec(id, id, "自定义", formula,
                FactorSpec.Kind.CUSTOM, 1, compiled.dependencies(), compiled.warmupBars(),
                false, FactorSpec.PitSource.NONE, FactorSpec.ALL_ASSETS, true,
                FactorSpec.DIRECTION_NONE, FactorSpec.UNIT_NONE, FactorSpec.STABILITY_STABLE,
                formula, FactorSpec.LANG_DSL, compiled.inputWindows(), 1));
        return registry;
    }

    @Test
    void builtinFactorPathUnchanged() {
        // 内置列路径（默认构造，无注册因子参与）——回归护栏
        FactorRankResearchStrategy strategy = new FactorRankResearchStrategy();
        List<Double> scores = scoresOf(strategy, "momentum_20d");
        assertThat(scores).containsExactly(50.0, 0.0, 100.0);
    }

    @Test
    void customDslFactorScoresIdenticallyToEquivalentBuiltin() {
        // 自定义因子用 change_pct 累乘等价 momentum_20d 不便，直接复用内置 momentum_20d
        // 的语义：close / ts_delay(close, 20) - 1
        FactorRegistry registry = registryWithCustom("uf_mom20",
                "close / ts_delay(close, 20) - 1");
        FactorRankResearchStrategy strategy = new FactorRankResearchStrategy(registry);

        List<Double> customScores = scoresOf(strategy, "uf_mom20");
        List<Double> builtinScores = scoresOf(new FactorRankResearchStrategy(), "momentum_20d");
        assertThat(customScores)
                .as("自定义因子与等价内置列同分（两条路径口径一致）")
                .containsExactly(builtinScores.toArray(new Double[0]));
    }

    @Test
    void compositeFactorScoresThroughMembers() {
        // 复合因子 = 两成员加权：单成员 close 权重 1（面板必有列，不依赖 derived 族）
        // → 截面 min-max 与内置 close 列同分。注：TestBars 不填 derived 族指标，
        // 故不能用 momentum_20d 这类需 derived 列的成员。
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        registry.register(new FactorSpec("cf_close", "收盘复合", "复合",
                "1*close", FactorSpec.Kind.COMPOSITE, 1, Set.of("close"), 1,
                false, FactorSpec.PitSource.NONE, FactorSpec.ALL_ASSETS, true,
                FactorSpec.DIRECTION_NONE, FactorSpec.UNIT_NONE, FactorSpec.STABILITY_STABLE,
                "1*close", FactorSpec.LANG_DSL));
        FactorRankResearchStrategy strategy = new FactorRankResearchStrategy(registry);

        List<Double> compositeScores = scoresOf(strategy, "cf_close");
        // close 截面：A/B/C 末根 = 110/100/120 → min-max = 0.5/0.0/1.0 → ×100
        assertThat(compositeScores).containsExactly(50.0, 0.0, 100.0);
    }

    @Test
    void unknownFactorStillFailsClosed() {
        FactorRankResearchStrategy strategy = new FactorRankResearchStrategy();
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), params("nope_factor"));
        assertThatThrownBy(() -> strategy.evaluateCrossSection(windows(), p))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported factor");
    }

    @Test
    void emptyWindowsYieldEmptySignals() {
        FactorRegistry registry = registryWithCustom("uf_mom20", "close / ts_delay(close, 20) - 1");
        FactorRankResearchStrategy strategy = new FactorRankResearchStrategy(registry);
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), params("uf_mom20"));
        assertThat(strategy.evaluateCrossSection(List.of(), p)).isEmpty();
    }
}
