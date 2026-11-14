package com.cosine.stock.domain.strategy;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 策略元数据目录（checkpoint §二十八 META 面 + §三十五 asset_types 面）：
 * 全量条目 asset_types 非空；ETF-capable 集合 = 上游 seeds META 声明
 * ["stock","etf"] 的 13 只逐 id 对拍；stock-only 代表条目不含 etf。
 */
class StrategyMetaCatalogTest {

    /** 上游 strategy/seeds/*.py META.asset_types 含 "etf" 的全集（§三十五转写源）。 */
    static final List<String> UPSTREAM_ETF_CAPABLE = List.of(
            "boll_breakout", "breakout_new_high_60d", "low_volatility_leader",
            "bullish_alignment", "rsi_midline_pullback", "ma_convergence_breakout",
            "ma_golden_cross", "macd_golden", "pullback_to_support",
            "n_day_low_reversal", "trend_breakout", "volume_price_surge",
            "oversold_bounce");

    @Test
    void everyEntryDeclaresNonEmptyAssetTypes() {
        for (StrategyMetaCatalog.Meta meta : StrategyMetaCatalog.ALL) {
            assertThat(meta.assetTypes())
                    .as("asset_types of %s", meta.id())
                    .isNotEmpty()
                    .allSatisfy(t -> assertThat(t).isIn("stock", "etf"));
            assertThat(meta.assetTypes().get(0)).isEqualTo("stock");
        }
    }

    @Test
    void etfCapableSetMatchesUpstreamSeeds() {
        List<String> javaCapable = StrategyMetaCatalog.ALL.stream()
                .filter(StrategyMetaCatalog.Meta::etfCapable)
                .map(StrategyMetaCatalog.Meta::id)
                .sorted()
                .toList();
        assertThat(javaCapable)
                .containsExactlyInAnyOrderElementsOf(
                        UPSTREAM_ETF_CAPABLE.stream().sorted().toList());
    }

    @Test
    void stockOnlyEntriesStayStockOnly() {
        // 涨停/连板/炸板域与高换手域上游声明 stock-only（ETF 无该行情语义）
        for (String id : List.of("consecutive_limit_ups", "limit_up_momentum",
                "near_limit_up", "active_limit_gene", "broken_board_recovery",
                "high_turnover_surge", "strong_open")) {
            var meta = StrategyMetaCatalog.metaFor(id);
            assertThat(meta).as("meta of %s", id).isNotNull();
            assertThat(meta.etfCapable()).as("etfCapable of %s", id).isFalse();
            assertThat(meta.assetTypes()).containsExactly("stock");
        }
    }

    @Test
    void unknownIdHasNoMeta() {
        assertThat(StrategyMetaCatalog.metaFor("__no_such__")).isNull();
    }
}
