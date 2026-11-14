package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * composite 组合在回测编排链的端到端证据：组合 id 经 {@code CompositeLookup}
 * 缝解析（domain 纯 Java 边界不破）→ children 展开逐日评估 → {@link
 * com.cosine.stock.domain.strategy.CompositeMerge} 合并回填组合命名列 → 掩码合并
 * → 矩阵 → 引擎。golden 三件：融合分（排名归一加权 ×100）、并集准入（跨日）、
 * <b>退出源投影</b>（子 exit 仅在自己持仓窗口生效——「B 的退出信号平掉 A 的仓位」
 * 的幽灵平仓在合并器挡掉，引擎级 exitReason 可分辨）。
 */
class CompositeBacktestServiceTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);
    private static final LocalDate D2 = LocalDate.of(2025, 6, 3);
    private static final LocalDate D3 = LocalDate.of(2025, 6, 4);
    private static final LocalDate D4 = LocalDate.of(2025, 6, 5);

    /** A.SZ / B.SZ × D1..D4，价格平坦（不触板、无锁标志干扰）。 */
    private static StrategyBacktestService.PanelData panelData() {
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        bars.put("A.SZ", List.of(
                bar("A.SZ", D1), bar("A.SZ", D2), bar("A.SZ", D3), bar("A.SZ", D4)));
        bars.put("B.SZ", List.of(
                bar("B.SZ", D1), bar("B.SZ", D2), bar("B.SZ", D3), bar("B.SZ", D4)));
        return new StrategyBacktestService.PanelData(bars, Map.of());
    }

    private static StrategyBar bar(String symbol, LocalDate date) {
        EnrichedRow row = new EnrichedRow(symbol, date, 10.0, 10.1, 9.9, 10.0,
                1_000_000.0, null, 10.0, 10.1, 9.9, null, 0, 0, null);
        TrendBasicIndicators trend = new TrendBasicIndicators(
                10.0, null, 10.0, null, 10.0, null, 1.0, null);
        return new StrategyBar(row, trend, null, null);
    }

    /** child_a：D2 命中 enterA；D3 命中双标的（A=0.9、B=0.3）。 */
    private static BuiltinStrategy childA() {
        return new BuiltinStrategy() {
            @Override
            public String id() {
                return "child_a";
            }

            @Override
            public String name() {
                return "甲";
            }

            @Override
            public String description() {
                return "";
            }

            @Override
            public List<StrategyParam> paramsSchema() {
                return List.of();
            }

            @Override
            public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
                LocalDate date = window.latest().date();
                if (date.equals(D2)) {
                    return StrategySignal.of("A.SZ".equals(window.symbol()), false);
                }
                if (date.equals(D3)) {
                    return new StrategySignal(true, false,
                            "A.SZ".equals(window.symbol()) ? 0.9 : 0.3, null);
                }
                return StrategySignal.none();
            }
        };
    }

    /** child_b：D2 命中 B；D3 出场 B（且越权出场 A——投影测试点）。 */
    private static BuiltinStrategy childB() {
        return new BuiltinStrategy() {
            @Override
            public String id() {
                return "child_b";
            }

            @Override
            public String name() {
                return "乙";
            }

            @Override
            public String description() {
                return "";
            }

            @Override
            public List<StrategyParam> paramsSchema() {
                return List.of();
            }

            @Override
            public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
                LocalDate date = window.latest().date();
                if (date.equals(D2)) {
                    return StrategySignal.of("B.SZ".equals(window.symbol()), false);
                }
                if (date.equals(D3)) {
                    return StrategySignal.of(false, true);
                }
                return StrategySignal.none();
            }
        };
    }

    /** child_c：D2 命中 A 且给分 0.8（融合分对照子）。 */
    private static BuiltinStrategy childC() {
        return new BuiltinStrategy() {
            @Override
            public String id() {
                return "child_c";
            }

            @Override
            public String name() {
                return "丙";
            }

            @Override
            public String description() {
                return "";
            }

            @Override
            public List<StrategyParam> paramsSchema() {
                return List.of();
            }

            @Override
            public StrategySignal evaluate(StrategyWindow window, StrategyParams params) {
                if (!window.latest().date().equals(D2)) {
                    return StrategySignal.none();
                }
                return new StrategySignal(true, false, 0.8, null);
            }
        };
    }

    private static StrategyRegistry registry(BuiltinStrategy... strategies) {
        return StrategyRegistry.of(List.of(strategies));
    }

    private static StrategyBacktestService.StrategyBacktestRequest request(
            StrategyRegistry registry, CompositeStrategy combo, String... entryIds) {
        return StrategyBacktestService.StrategyBacktestRequest.builder()
                .data(panelData())
                .registry(registry)
                .entryStrategies(entryIds)
                .exitStrategies(entryIds)
                .compositeLookup(id -> id.equals(combo.id()) ? combo : null)
                .build();
    }

    @Test
    void compositeEntryMergesChildrenAndFusesScores() {
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                "child_a", "child_b", "甲", "乙");
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(
                request(registry(childA(), childB()), combo, combo.id()));
        // 轴：行 0-3=A（D1..D4）、行 4-7=B；timeId 2 = D3
        assertThat(matrix.timeCount()).isEqualTo(4);
        assertThat(matrix.assetCount()).isEqualTo(2);
        // 并集准入：child_a D3 双命中 → A、B 都入场（close_t 无右移）
        assertThat(matrix.entry(2, 0)).isTrue();
        assertThat(matrix.entry(2, 1)).isTrue();
        // 融合分：child_a D3 截面排名 A=1.0/B=0.0，child_b D3 未命中；
        // A = 1.0×0.5/0.5×100 = 100.0；B = 0.0×0.5/0.5×100 = 0.0
        assertThat(matrix.score(2, 0)).isEqualTo((double) (float) 100.0);
        assertThat(matrix.score(2, 1)).isEqualTo(0.0);
        // 信号归因（checkpoint §三十一，上游 composite.py entry_signal_code「首命中
        // 子编码」+ ids 表 composite:{child} 同语义）：D2 A=child_a 命中、B=child_b
        // 命中（并集准入）→ 逐子归因；D3 双格均仅 child_a 命中 → 首命中子胜
        assertThat(matrix.entry(1, 0)).isTrue();
        assertThat(matrix.entry(1, 1)).isTrue();
        assertThat(matrix.entrySignalId(matrix.entrySignalCode(1, 0)))
                .isEqualTo("composite:child_a");
        assertThat(matrix.entrySignalId(matrix.entrySignalCode(1, 1)))
                .isEqualTo("composite:child_b");
        assertThat(matrix.entrySignalId(matrix.entrySignalCode(2, 0)))
                .isEqualTo("composite:child_a");
        assertThat(matrix.entrySignalId(matrix.entrySignalCode(2, 1)))
                .isEqualTo("composite:child_a");
        // 组合 exit：child_b D3 越权出场 A 被投影掉；B 在自身窗口内存活
        assertThat(matrix.exit(2, 0)).isFalse();
        assertThat(matrix.exit(2, 1)).isTrue();
    }

    @Test
    void compositeUnionAdmitsAcrossDaysFromEitherChild() {
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                "child_a", "child_c", "甲", "丙");
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(
                request(registry(childA(), childB(), childC()), combo, combo.id()));
        // child_a D2 命中 A；child_c D2 双命中（A、B 各 0.8 分）→ D2 A 并集准入
        // 融合分：child_a A 单候选 → 中性 0.5；child_c D2 截面 A/B 并列 0.8 →
        // 稳定排名 A=1.0 → (0.5×0.5 + 1.0×0.5)/1.0×100 = 75.0
        assertThat(matrix.entry(1, 0)).isTrue();
        assertThat(matrix.score(1, 0)).isEqualTo((double) (float) 75.0);
    }

    @Test
    void compositeRankNormalizationSpreadsWithinDay() {
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                "child_a", "child_c", "甲", "丙");
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(
                request(registry(childA(), childB(), childC()), combo, combo.id()));
        // D3：child_a 双命中（A=0.9 → 1.0、B=0.3 → 0.0）；child_c 未命中
        // A = 1.0×0.5/0.5×100 = 100.0；B = 0.0 → 0.0
        assertThat(matrix.score(2, 0)).isEqualTo((double) (float) 100.0);
        assertThat(matrix.score(2, 1)).isEqualTo(0.0);
    }

    @Test
    void exitProjectionKeepsGhostCloseAwayAtEngineLevel() {
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                "child_a", "child_b", "甲", "乙");
        SimResult result = StrategyBacktestService.run(
                request(registry(childA(), childB()), combo, combo.id()));
        assertThat(result.stats().error()).isNull();
        // A：child_a D2 入场；D3 child_b 越权出场被投影 → 持有到末日 end
        // B：child_b D2 入场；D3 自家出场在窗口内 → signal 出场
        TradeRecord tradeA = result.trades().stream()
                .filter(t -> "A.SZ".equals(t.symbol())).findFirst().orElseThrow();
        assertThat(tradeA.entryDate()).isEqualTo(D2);
        assertThat(tradeA.exitDate()).isEqualTo(D4);
        assertThat(tradeA.exitReason()).isEqualTo("end");
        TradeRecord tradeB = result.trades().stream()
                .filter(t -> "B.SZ".equals(t.symbol())).findFirst().orElseThrow();
        assertThat(tradeB.entryDate()).isEqualTo(D2);
        assertThat(tradeB.exitDate()).isEqualTo(D3);
        assertThat(tradeB.exitReason()).isEqualTo("signal");
    }

    @Test
    void compositeParamsOverrideMergeModeAndConfirm() {
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                "child_a", "child_c", "甲", "丙");
        // intersect + min_confirm=2：仅 D2 A 双子命中 → 入场；D3 只 child_a → 拒
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(registry(childA(), childB(), childC()))
                        .entryStrategies(combo.id())
                        .exitStrategies(combo.id())
                        .params(Map.of(combo.id(), StrategyParams.of(
                                combo.paramsSchema(),
                                Map.of("merge_mode", "intersect", "min_confirm", 2))))
                        .compositeLookup(id -> id.equals(combo.id()) ? combo : null)
                        .build();
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(request);
        assertThat(matrix.entry(1, 0)).isTrue();    // D2 A：双确认
        assertThat(matrix.entry(2, 0)).isFalse();   // D3 A：仅 child_a
        assertThat(matrix.entry(2, 1)).isFalse();   // D3 B：仅 child_a
    }

    @Test
    void nestedCompositeChildFailsClosed() {
        CompositeStrategy inner = CompositeStrategy.guardianCombo("child_a", "child_c", "甲", "丙");
        CompositeStrategy outer = CompositeStrategy.guardianCombo(inner.id(), "child_b", "外", "乙");
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(registry(childA(), childB(), childC()))
                        .entryStrategies(outer.id())
                        .exitStrategies(outer.id())
                        .compositeLookup(id -> id.equals(inner.id()) ? inner
                                : id.equals(outer.id()) ? outer : null)
                        .build();
        assertThatThrownBy(() -> StrategyBacktestService.prepareMatrix(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nest");
    }

    @Test
    void unknownCompositeChildFailsClosed() {
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                "no_such_child", "child_b", "缺", "乙");
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panelData())
                        .registry(registry(childA(), childB()))
                        .entryStrategies(combo.id())
                        .exitStrategies(combo.id())
                        .compositeLookup(id -> id.equals(combo.id()) ? combo : null)
                        .build();
        assertThatThrownBy(() -> StrategyBacktestService.prepareMatrix(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown strategy id");
    }
}
