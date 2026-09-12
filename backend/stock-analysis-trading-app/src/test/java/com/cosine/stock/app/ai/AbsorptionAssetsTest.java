package com.cosine.stock.app.ai;

import com.cosine.stock.app.strategy.StrategyLibrary;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 吸收矩阵 2026-09-13 落地件回归：VT RunManifest 方法学指纹（确定性/敏感性）+
 * DSA 策略资产库（15 套原文移植、别名解析）。
 */
class AbsorptionAssetsTest {

    @Test
    void methodologyHashIsDeterministicAndPromptSensitive() {
        String a = RunManifest.methodologyHash("deepseek-flash", Map.of(
                "technical", "prompt-A", "risk", "prompt-B"));
        String again = RunManifest.methodologyHash("deepseek-flash", Map.of(
                "risk", "prompt-B", "technical", "prompt-A"));   // 键序无关
        assertThat(again).isEqualTo(a);
        assertThat(a).hasSize(64).matches("[0-9a-f]{64}");

        String changed = RunManifest.methodologyHash("deepseek-flash", Map.of(
                "technical", "prompt-A v2", "risk", "prompt-B"));
        assertThat(changed).isNotEqualTo(a);   // 提示词变更 → 指纹变化

        String otherModel = RunManifest.methodologyHash("deepseek-pro", Map.of(
                "technical", "prompt-A", "risk", "prompt-B"));
        assertThat(otherModel).isNotEqualTo(a);   // 模型变更 → 指纹变化
    }

    @Test
    void strategyLibraryLoadsDsaAssetsAndResolvesAliases() {
        StrategyLibrary library = new StrategyLibrary();
        assertThat(library.all()).hasSize(15);   // DSA strategies/*.yaml 原文移植数
        // 中文别名解析（DSA 资产的 aliases 键）
        assertThat(library.byNameOrAlias("bull_trend")).isPresent();
        assertThat(library.byNameOrAlias("缩量回踩")).isPresent();
        // instructions 全文保留（方法论在 YAML，非代码内联）
        assertThat(library.byNameOrAlias("bull_trend").orElseThrow().instructions())
                .contains("分析框架").contains("止损");
        // category/market_regimes 投影
        assertThat(library.all()).allSatisfy(a -> {
            assertThat(a.name()).isNotBlank();
            assertThat(a.instructions()).isNotBlank();
        });
    }
}
