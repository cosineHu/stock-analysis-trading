package com.cosine.stock.domain.strategy.builtin;

import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.strategy.TestBars;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 因子排名研究（票 M2-06 AC2；语义 = builtin/factor_rank_research.py——截面
 * min-max 归一化加权评分 + 阈值/top_rank 截断）。
 */
class FactorRankResearchStrategyTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private final FactorRankResearchStrategy strategy = new FactorRankResearchStrategy();

    private static final String A = "000001.SZ";
    private static final String B = "000651.SZ";
    private static final String C = "600519.SH";

    private StrategyWindow momentumWindow(String symbol, double momentum20) {
        // 21 根 bar 线性渐涨：close[20]/close[0] − 1 = momentum20
        var bars = new java.util.ArrayList<com.cosine.stock.domain.strategy.StrategyBar>();
        for (int i = 0; i <= 20; i++) {
            bars.add(TestBars.bar(symbol, D0.plusDays(i)).close(100.0 * (1 + momentum20 * i / 20.0))
                    .build());
        }
        return TestBars.window(symbol, bars);
    }

    private Map<String, Object> rawParams(double entry, double exit, int topRank) {
        Map<String, Object> scoring = new LinkedHashMap<>();
        scoring.put("momentum_20d", 1.0);
        Map<String, Object> raw = new HashMap<>();
        raw.put("entry_score", entry);
        raw.put("exit_score", exit);
        raw.put("top_rank", topRank);
        raw.put("scoring", scoring);
        raw.put("directions", Map.of());
        return raw;
    }

    @Test
    void crossSectionScoreRanksAndTruncates() {
        // 三标的动量 20%/10%/0% → 归一化 1.0/0.5/0.0 → 分 100/50/0
        List<StrategyWindow> windows = List.of(
                momentumWindow(A, 10.0), momentumWindow(B, 0.0), momentumWindow(C, 20.0));
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), rawParams(70, 40, 20));
        List<StrategySignal> signals = strategy.evaluateCrossSection(windows, p);

        assertThat(signals).hasSize(3);
        assertThat(signals.get(0).score()).isCloseTo(50.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(signals.get(0).hit()).isFalse();    // 50 < 70
        assertThat(signals.get(1).score()).isCloseTo(0.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(signals.get(1).exit()).isTrue();    // 0 ≤ 40
        assertThat(signals.get(2).score()).isCloseTo(100.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(signals.get(2).hit()).isTrue();     // 100 ≥ 70
    }

    @Test
    void topRankTruncatesStableBySymbolOrder() {
        // 三标的同分（并列）：top_rank=1 只取截面轴序（symbol 升序）第一个
        List<StrategyWindow> windows = List.of(
                momentumWindow(A, 10.0), momentumWindow(B, 10.0), momentumWindow(C, 10.0));
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), rawParams(10, 5, 1));
        List<StrategySignal> signals = strategy.evaluateCrossSection(windows, p);
        assertThat(signals.get(0).hit()).isTrue();
        assertThat(signals.get(1).hit()).isFalse();
        assertThat(signals.get(2).hit()).isFalse();
    }

    @Test
    void missingFactorValueZeroesScore() {
        // B 窗口只有 1 根 bar → momentum_20d NaN → all_finite 门控清零 → 不入场且不出场? 
        // （0 ≤ exit_score → 出场仍为真，与 .py 的 score=0 一致）
        List<StrategyWindow> windows = List.of(
                momentumWindow(A, 20.0),
                TestBars.window(B, List.of(TestBars.bar(B, D0).close(100).build())),
                momentumWindow(C, 0.0));
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), rawParams(70, 40, 20));
        List<StrategySignal> signals = strategy.evaluateCrossSection(windows, p);
        assertThat(signals.get(1).score()).isCloseTo(0.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(signals.get(1).hit()).isFalse();
        // 归一化只在 finite 子集上：A/C 间 20%/0% → 分 100/0
        assertThat(signals.get(0).score()).isCloseTo(100.0, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void directionLowFlipsNormalization() {
        Map<String, Object> raw = rawParams(70, 40, 20);
        raw.put("directions", Map.of("momentum_20d", "low"));
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), raw);
        List<StrategyWindow> windows = List.of(
                momentumWindow(A, 0.0), momentumWindow(B, 10.0), momentumWindow(C, 20.0));
        List<StrategySignal> signals = strategy.evaluateCrossSection(windows, p);
        assertThat(signals.get(0).score()).isCloseTo(100.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(signals.get(0).hit()).isTrue();
        assertThat(signals.get(2).score()).isCloseTo(0.0, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void validationsFailClosed() {
        // scoring 缺失
        assertThatThrownBy(() -> StrategyParams.of(strategy.paramsSchema(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        // exit_score > entry_score
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), rawParams(40, 70, 20));
        List<StrategyWindow> windows = List.of(momentumWindow(A, 10.0));
        assertThatThrownBy(() -> strategy.evaluateCrossSection(windows, p))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exit_score");
        // 因子数超限（>4）：evaluate 时 fail-closed
        Map<String, Object> raw = rawParams(70, 40, 20);
        ((Map<String, Object>) raw.get("scoring")).put("change_pct", 1.0);
        ((Map<String, Object>) raw.get("scoring")).put("vol_ratio_5d", 1.0);
        ((Map<String, Object>) raw.get("scoring")).put("ma5", 1.0);
        ((Map<String, Object>) raw.get("scoring")).put("amount", 1.0);   // 5 个
        StrategyParams tooMany = StrategyParams.of(strategy.paramsSchema(), raw);
        assertThatThrownBy(() -> strategy.evaluateCrossSection(windows, tooMany))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 4 factors");
        // directions 键不在 scoring 内
        Map<String, Object> badDir = rawParams(70, 40, 20);
        badDir.put("directions", Map.of("unknown_factor", "high"));
        StrategyParams p2 = StrategyParams.of(strategy.paramsSchema(), badDir);
        assertThatThrownBy(() -> strategy.evaluateCrossSection(windows, p2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("directions");
        // directions 值非法
        Map<String, Object> badValue = rawParams(70, 40, 20);
        badValue.put("directions", Map.of("momentum_20d", "up"));
        StrategyParams p3 = StrategyParams.of(strategy.paramsSchema(), badValue);
        assertThatThrownBy(() -> strategy.evaluateCrossSection(windows, p3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("direction");
        // 不支持的因子
        Map<String, Object> badFactor = rawParams(70, 40, 20);
        ((Map<String, Object>) badFactor.get("scoring")).clear();
        ((Map<String, Object>) badFactor.get("scoring")).put("no_such_factor", 1.0);
        StrategyParams p4 = StrategyParams.of(strategy.paramsSchema(), badFactor);
        assertThatThrownBy(() -> strategy.evaluateCrossSection(windows, p4))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported factor");
    }

    @Test
    void perSymbolEvaluateExplicitlyUnsupported() {
        StrategyParams p = StrategyParams.of(strategy.paramsSchema(), rawParams(70, 40, 20));
        assertThatThrownBy(() -> strategy.evaluate(momentumWindow(A, 10.0), p))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("evaluateCrossSection");
        assertThat(strategy).isInstanceOf(CrossSectionalStrategy.class);
    }
}
