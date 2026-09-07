package com.cosine.stock.domain.strategy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 策略注册表（票 M2-06 AC1/AC4）：26 个 builtin 全量注册、fail-closed 查找、
 * id 升序列表。
 */
class StrategyRegistryTest {

    @Test
    void registersAll26Builtins() {
        StrategyRegistry registry = StrategyRegistry.withBuiltinDefaults();
        assertThat(registry.size()).isEqualTo(26);
        assertThat(registry.all()).extracting(BuiltinStrategy::id).isSorted();
        // vendored builtin/*.py 的 26 个 id 全部在册（.py 文件名即 id，snake_case）
        List<String> expected = List.of(
                "active_limit_gene", "boll_breakout", "breakout_new_high_60d",
                "broken_board_recovery", "bullish_alignment", "consecutive_limit_ups",
                "factor_rank_research", "high_turnover_surge", "limit_up_momentum",
                "long_lower_shadow_reversal", "low_volatility_leader",
                "ma_convergence_breakout", "ma_golden_cross", "macd_below_zero_revival",
                "macd_golden", "n_day_low_reversal", "near_limit_up", "oversold_bounce",
                "oversold_reversal", "platform_consolidation_breakout",
                "pullback_ma20_bounce", "pullback_to_support", "rsi_midline_pullback",
                "strong_open", "trend_breakout", "volume_price_surge");
        assertThat(registry.all()).extracting(BuiltinStrategy::id)
                .containsExactlyElementsOf(expected);
    }

    @Test
    void lookupIsFailClosed() {
        StrategyRegistry registry = StrategyRegistry.withBuiltinDefaults();
        assertThatThrownBy(() -> registry.get("no_such_strategy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown strategy id: no_such_strategy");
        assertThat(registry.find("no_such_strategy")).isEmpty();
        assertThat(registry.find("ma_golden_cross")).isPresent();
    }

    @Test
    void everyStrategyCarriesSchemaWithDefaultsAndDescription() {
        for (BuiltinStrategy s : StrategyRegistry.withBuiltinDefaults().all()) {
            assertThat(s.id()).isNotBlank();
            assertThat(s.name()).isNotBlank();
            assertThat(s.description()).isNotBlank();
            assertThat(s.paramsSchema()).isNotEmpty();
            boolean hasRequired = s.paramsSchema().stream().anyMatch(StrategyParam::required);
            if (hasRequired) {
                // 仅 factor_rank_research：scoring 必填映射无缺省 → 全缺省装配 fail-closed
                assertThat(s.id()).isEqualTo("factor_rank_research");
                assertThatThrownBy(() -> StrategyParams.defaults(s.paramsSchema()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("scoring");
            } else {
                StrategyParams.defaults(s.paramsSchema());
            }
            assertThat(s.id()).isEqualTo(s.id().toLowerCase(Locale.ROOT));
        }
    }

    @Test
    void duplicateIdsRejected() {
        BuiltinStrategy a = new MaGoldenCrossStub();
        assertThatThrownBy(() -> StrategyRegistry.of(List.of(a, new MaGoldenCrossStub())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate strategy id: ma_golden_cross");
    }

    private static final class MaGoldenCrossStub implements BuiltinStrategy {
        @Override
        public String id() {
            return "ma_golden_cross";
        }

        @Override
        public String name() {
            return "stub";
        }

        @Override
        public String description() {
            return "stub";
        }

        @Override
        public List<StrategyParam> paramsSchema() {
            return List.of(StrategyParam.bool("x", "x", true));
        }

        @Override
        public StrategySignal evaluate(StrategyWindow w, StrategyParams p) {
            return StrategySignal.none();
        }
    }
}
