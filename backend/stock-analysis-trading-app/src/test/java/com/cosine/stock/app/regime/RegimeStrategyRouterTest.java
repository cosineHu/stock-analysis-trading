package com.cosine.stock.app.regime;

import java.util.List;
import java.util.Map;

import com.cosine.stock.app.strategy.StrategyLibrary;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 周期→策略框架路由（M12-P1）：六阶段↔DSA market_regimes 标签映射的
 * 确定性 + 红线（轻量行不带 instructions 大文本）。
 * StrategyLibrary 真装载（classpath:strategies/*.yaml 15 套在 app 模块
 * resources，无桩——资产本体即测试夹具）。
 */
class RegimeStrategyRouterTest {

    private final RegimeStrategyRouter router = new RegimeStrategyRouter(new StrategyLibrary());

    @Test
    void allSixPhasesRouteToExpectedRegimeLabels() {
        assertThat(router.regimeLabelFor("rally")).isEqualTo("trending_up");
        assertThat(router.regimeLabelFor("climax")).isEqualTo("volatile");
        assertThat(router.regimeLabelFor("ignite")).isEqualTo("sector_hot");
        assertThat(router.regimeLabelFor("ebb")).isEqualTo("trending_down");
        assertThat(router.regimeLabelFor("ice")).isEqualTo("trending_down");
        assertThat(router.regimeLabelFor("repair")).isEqualTo("sideways");
        // 未知阶段不猜
        assertThat(router.regimeLabelFor("unknown")).isNull();
    }

    @Test
    void everyPhaseYieldsNonEmptySuggestions() {
        for (String phase : List.of("rally", "climax", "ignite", "ebb", "ice", "repair")) {
            List<StrategyLibrary.StrategyAsset> assets = router.suggest(phase);
            assertThat(assets).as("phase=%s 应命中至少一套框架", phase).isNotEmpty();
            String label = router.regimeLabelFor(phase);
            assertThat(assets).allSatisfy(a ->
                    assertThat(a.marketRegimes()).contains(label));
        }
    }

    @Test
    void suggestRowsCarryLightProjectionWithoutInstructions() {
        List<Map<String, Object>> rows = router.suggestRows("rally");
        assertThat(rows).isNotEmpty();
        for (Map<String, Object> row : rows) {
            assertThat(row).containsKeys("name", "display_name", "description",
                    "category", "aliases", "market_regimes");
            assertThat(row).doesNotContainKey("instructions");   // 大文本不进列表载荷
        }
        // rally→trending_up 应命中含默认多头趋势（default_router 资产）
        assertThat(rows).extracting(r -> r.get("name")).contains("bull_trend");
    }

    @Test
    void unknownPhaseYieldsEmptyListNotGuess() {
        assertThat(router.suggest("nonsense")).isEmpty();
        assertThat(router.suggest(null)).isEmpty();
        assertThat(router.suggestRows("nonsense")).isEmpty();
    }
}
