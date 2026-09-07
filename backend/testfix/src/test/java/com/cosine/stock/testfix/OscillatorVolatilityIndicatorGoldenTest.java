package com.cosine.stock.testfix;

import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicatorCalculator;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票03 实逻辑 golden：domain 振荡/波动族指标计算器
 * （{@link OscillatorVolatilityIndicatorCalculator}）对拍 vendored TSP
 * {@code compute_enriched} 真跑产出的指标期望切片
 * （expected/indicators/part.parquet 新增 12 列，生成脚本
 * {@code scripts/testfix/generate-fixtures.py}）。
 *
 * <p>被测管道（逐 symbol）：seed 原始日K → 停牌过滤 → 前复权（因子含窗口内
 * ≥10 次除权事件——指标在复权价上计算）→ 振荡/波动族 12 列。
 *
 * <p>对拍列（TSP pipeline.compute_indicators 振荡/波动段逐列镜像）：
 * macd_dif/dea/hist（EMA12/26 闭式递推，行 0 即产出）、rsi_6/14/24
 * （Wilder 平滑；<b>TSP 实际窗口 6/14/24，无 rsi_12</b>）、boll_upper/lower
 * （ma20 ± 2σ，ddof=1；<b>TSP 无 boll_mid</b>）、kdj_k/d/j（9 日 RSV 窗 +
 * α=1/3 递推，种子 = 首个 RSV 非 50）、atr_14（TR Wilder 平滑 α=1/14，
 * 首行 TR = high−low）。<b>冷启动口径</b>：窗口头部 null（boll 19 行 / kdj 8 行）
 * 本身参与比对（NaN/null 等价 + 浮点相对容差由 {@link GoldenCompare} 承载），
 * 20 标的 × 241 交易日全量逐列逐行，无跳行。
 */
class OscillatorVolatilityIndicatorGoldenTest {

    static GoldenTable expected;
    static List<KlineRow> rawRows;
    static List<AdjustmentFactor> factors;

    @BeforeAll
    static void load() {
        expected = Fixtures.expectedOscillatorIndicators();
        rawRows = Fixtures.seedKline();
        factors = Fixtures.adjFactors();
    }

    @Test
    void oscillatorVolatilityIndicatorColumnsMatchTspComputeEnriched() {
        Map<String, List<KlineRow>> bySymbol = new HashMap<>();
        for (KlineRow row : rawRows) {
            bySymbol.computeIfAbsent(row.symbol(), s -> new ArrayList<>()).add(row);
        }
        Map<String, List<AdjustmentFactor>> factorsBySymbol = new HashMap<>();
        for (AdjustmentFactor f : factors) {
            factorsBySymbol.computeIfAbsent(f.symbol(), s -> new ArrayList<>()).add(f);
        }

        GoldenTable.Builder actual = GoldenTable.builder(Fixtures.OSCILLATOR_VOLATILITY_COLUMNS);
        for (Map.Entry<String, List<KlineRow>> e : bySymbol.entrySet()) {
            String symbol = e.getKey();
            List<KlineRow> rows = e.getValue();   // seedKline 已按 date 升序
            List<KlineRow> effective = HaltDayFilter.filter(rows);
            List<KlineRow> adjusted = ForwardAdjustmentCalculator.forwardAdjust(
                    effective, factorsBySymbol.getOrDefault(symbol, List.of()));
            List<OscillatorVolatilityIndicators> indicators =
                    OscillatorVolatilityIndicatorCalculator.compute(adjusted);

            for (int i = 0; i < adjusted.size(); i++) {
                KlineRow row = adjusted.get(i);
                OscillatorVolatilityIndicators ind = indicators.get(i);
                actual.row(Fixtures.key(symbol, row.date()),
                        symbol, row.date(),
                        ind.macdDif(), ind.macdDea(), ind.macdHist(),
                        ind.rsi6(), ind.rsi14(), ind.rsi24(),
                        ind.bollUpper(), ind.bollLower(),
                        ind.kdjK(), ind.kdjD(), ind.kdjJ(),
                        ind.atr14());
            }
        }

        // 覆盖锚点：期望切片全量键覆盖（种子无停牌行——无行被过滤丢弃）
        assertThat(rawRows).hasSize(expected.rowCount());
        GoldenCompare.assertMatches(expected, actual.build());
    }

    /**
     * 期望切片确含冷启动预热 null（口径行使锚点）：
     * boll 20 日窗头部 19 行 null/标的；kdj 9 日窗头部 8 行 null/标的且
     * <b>无额外 NaN 污染行</b>（种子标的高低价常态波动，零区间不出现）；
     * macd/rsi/atr 行 0 即产出（EMA/Wilder 种子语义）→ 全程 0 null。
     */
    @Test
    void expectedFixtureCarriesColdStartRampUpNulls() {
        long bollNulls = expected.keys().stream()
                .filter(k -> expected.value(k, "boll_upper") == null).count();
        long kdjKNulls = expected.keys().stream()
                .filter(k -> expected.value(k, "kdj_k") == null).count();
        long kdjDNulls = expected.keys().stream()
                .filter(k -> expected.value(k, "kdj_d") == null).count();
        long kdjJNulls = expected.keys().stream()
                .filter(k -> expected.value(k, "kdj_j") == null).count();
        long macdNulls = expected.keys().stream()
                .filter(k -> expected.value(k, "macd_dif") == null
                        || expected.value(k, "macd_dea") == null
                        || expected.value(k, "macd_hist") == null).count();
        long rsiNulls = expected.keys().stream()
                .filter(k -> expected.value(k, "rsi_6") == null
                        || expected.value(k, "rsi_14") == null
                        || expected.value(k, "rsi_24") == null).count();
        long atrNulls = expected.keys().stream()
                .filter(k -> expected.value(k, "atr_14") == null).count();

        assertThat(bollNulls).isEqualTo(20 * 19);   // 20 标的 × 头部 19 行
        assertThat(kdjKNulls).isEqualTo(20 * 8);    // 20 标的 × 头部 8 行
        assertThat(kdjDNulls).isEqualTo(20 * 8);
        assertThat(kdjJNulls).isEqualTo(20 * 8);
        assertThat(macdNulls).isZero();             // EMA 行 0 即产出（dif₀ = 0）
        assertThat(rsiNulls).isZero();              // Wilder 种子 0，行 0 即产出
        assertThat(atrNulls).isZero();              // 首行 TR = high−low
    }
}
