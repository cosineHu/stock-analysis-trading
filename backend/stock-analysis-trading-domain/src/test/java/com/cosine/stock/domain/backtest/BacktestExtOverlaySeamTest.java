package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.signal.EntryOverlay;
import com.cosine.stock.domain.signal.SignalAiDefinition;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 回测扩展缝契约锁（M142，M138 登记的 allowsEntry 回测接线 + M140 ext 评估面的
 * 回测翻面）：①entryOverlays 逐策略 AND 进各自 entry 列（exit 不动——上游
 * strategy.py:1468「不影响已持仓卖出」）；②extLookup 缝供 overlay / csg_ 条件
 * 引用 ext_ 列（缺缝 = 恒缺 fail-closed）；③extEntryGate 对合并后掩码逐行裁决
 * （上游 apply_matrix_entry_filter 行级对偶）；④未知 overlay id loud。
 * 策略注入面沿用 ma_golden_cross（D3 金叉/死叉确定可控，StrategyBacktestServiceTest 同款）。
 */
class BacktestExtOverlaySeamTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);
    private static final LocalDate D2 = LocalDate.of(2025, 6, 3);
    private static final LocalDate D3 = LocalDate.of(2025, 6, 4);
    private static final LocalDate D4 = LocalDate.of(2025, 6, 5);

    /** A.SZ：D3 金叉入场（量比 2.0 过滤 + 收盘上 MA60）；B.SZ：D3 死叉出场。 */
    private static StrategyBacktestService.PanelData panelData() {
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        bars.put("A.SZ", List.of(
                bar("A.SZ", D1, 10.0, 9.5, 10.0, 9.0, 1.0),
                bar("A.SZ", D2, 10.5, 9.8, 10.0, 9.0, 1.0),
                bar("A.SZ", D3, 11.0, 11.5, 10.0, 9.0, 2.0),
                bar("A.SZ", D4, 11.55, 11.6, 10.2, 9.0, 1.0)));
        bars.put("B.SZ", List.of(
                bar("B.SZ", D1, 20.0, 20.5, 20.0, 19.0, 1.0),
                bar("B.SZ", D2, 19.8, 20.5, 20.0, 19.0, 1.0),
                bar("B.SZ", D3, 19.0, 18.5, 19.0, 19.0, 1.0),
                bar("B.SZ", D4, 18.0, 18.0, 19.0, 19.0, 1.0)));
        return new StrategyBacktestService.PanelData(bars,
                Map.of("A.SZ", "模拟A", "B.SZ", "模拟B"));
    }

    private static StrategyBar bar(String symbol, LocalDate date, double close,
                                   double ma5, double ma20, double ma60, double volRatio5d) {
        com.cosine.stock.domain.indicator.EnrichedRow row = new com.cosine.stock.domain.indicator.EnrichedRow(
                symbol, date, close, close, close, close, 1_000_000.0, null, close, close, close,
                null, 0, 0, null);
        com.cosine.stock.domain.indicator.TrendBasicIndicators trend =
                new com.cosine.stock.domain.indicator.TrendBasicIndicators(
                        ma5, null, ma20, null, ma60, null, volRatio5d, null);
        return new StrategyBar(row, trend, null, null);
    }

    private static StrategyBacktestService.StrategyBacktestRequest.Builder base() {
        return StrategyBacktestService.StrategyBacktestRequest.builder()
                .data(panelData())
                .registry(StrategyRegistry.withBuiltinDefaults())
                .entryStrategies("ma_golden_cross")
                .exitStrategies("ma_golden_cross");
    }

    /** 行索引：行序 = (date, symbol) 升序 → D3 行 = 2，A.SZ 列 = 0 / B.SZ 列 = 1。 */
    private static final int D3_ROW = 2;
    private static final int COL_A = 0;
    private static final int COL_B = 1;

    private static MarketMatrix runWith(java.util.function.UnaryOperator<
            StrategyBacktestService.StrategyBacktestRequest.Builder> tweak) {
        return StrategyBacktestService.prepareMatrix(tweak.apply(base()).build());
    }

    @Test
    void baselineEntryAtD3ForASZ() {
        MarketMatrix matrix = runWith(b -> b);
        assertThat(matrix.entry(D3_ROW, COL_A)).isTrue();
        assertThat(matrix.exit(D3_ROW, COL_B)).isTrue();   // B.SZ 死叉出场
    }

    @Test
    void overlayVetoKillsEntryButLeavesExitIntact() {
        // overlay 恒假（close > 999999）→ A.SZ D3 入场被否；B.SZ 死叉出场原样
        EntryOverlay veto = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", ">", "right", "999999"))));
        MarketMatrix matrix = runWith(b -> b.entryOverlays(Map.of("ma_golden_cross", veto)));
        assertThat(matrix.entry(D3_ROW, COL_A)).isFalse();
        assertThat(matrix.exit(D3_ROW, COL_B)).isTrue();
    }

    @Test
    void overlayPassKeepsEntry() {
        EntryOverlay pass = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", ">", "right", "1"))));
        MarketMatrix matrix = runWith(b -> b.entryOverlays(Map.of("ma_golden_cross", pass)));
        assertThat(matrix.entry(D3_ROW, COL_A)).isTrue();
    }

    @Test
    void overlayExtColumnViaExtLookup() {
        // overlay 引用 ext_ 列：值源 60 > 50 → 入场保留；缺值（NaN）→ fail-closed 否决
        EntryOverlay overlay = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "ext_flow_净流入", "op", ">", "right", "50"))),
                Set.of("ext_flow_净流入"));
        MarketMatrix hit = runWith(b -> b
                .entryOverlays(Map.of("ma_golden_cross", overlay))
                .extLookup((column, symbol, asOf) -> 60.0));
        assertThat(hit.entry(D3_ROW, COL_A)).isTrue();
        MarketMatrix missing = runWith(b -> b
                .entryOverlays(Map.of("ma_golden_cross", overlay))
                .extLookup((column, symbol, asOf) -> Double.NaN));
        assertThat(missing.entry(D3_ROW, COL_A)).isFalse();
        // 缺缝（extLookup null）→ 恒缺 → 否决（纯行情条件不受影响，ext 条件 fail-closed）
        MarketMatrix noSeam = runWith(b -> b
                .entryOverlays(Map.of("ma_golden_cross", overlay)));
        assertThat(noSeam.entry(D3_ROW, COL_A)).isFalse();
    }

    @Test
    void extEntryGateVetoesMergedMaskRowWise() {
        // 门缝：只放行 A.SZ@D3（即基线唯一入场格）→ 掩码不变；
        // 全 false → 入场清零，出场不动（门只 AND 进 entry）
        MarketMatrix passthrough = runWith(b -> b.extEntryGate(
                (symbol, date) -> symbol.equals("A.SZ") && date.equals(D3)));
        assertThat(passthrough.entry(D3_ROW, COL_A)).isTrue();
        MarketMatrix vetoAll = runWith(b -> b.extEntryGate((symbol, date) -> false));
        assertThat(vetoAll.entry(D3_ROW, COL_A)).isFalse();
        assertThat(vetoAll.exit(D3_ROW, COL_B)).isTrue();
    }

    @Test
    void customSignalWithExtColumnEvaluatesThroughSeam() {
        // csg_ 定义引用 ext_ 列：白名单扩（parseAndValidate 带 extFields）+ 值源
        // 60 > 50 → entry 命中；NaN → 不命中（校验域=求值域同扩的域内证据）
        SignalAiDefinition.Definition definition = SignalAiDefinition.parseAndValidate(
                Map.of("name", "扩列信号",
                        "conditions", List.of(Map.of(
                                "left", "ext_flow_净流入", "op", ">", "right", "50"))),
                Set.of("ext_flow_净流入"));
        CustomSignalLookup.CustomSignal custom =
                new CustomSignalLookup.CustomSignal("1", "entry", definition);
        MarketMatrix hit = runWith(b -> b
                .entryStrategies("csg_1")
                .customSignalLookup(id -> custom)
                .extLookup((column, symbol, asOf) -> 60.0));
        assertThat(hit.entry(D3_ROW, COL_A)).isTrue();
        MarketMatrix missing = runWith(b -> b
                .entryStrategies("csg_1")
                .customSignalLookup(id -> custom)
                .extLookup((column, symbol, asOf) -> Double.NaN));
        assertThat(missing.entry(D3_ROW, COL_A)).isFalse();
    }

    @Test
    void overlayForUnknownStrategyIdFailsClosed() {
        EntryOverlay overlay = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", ">", "right", "1"))));
        assertThatThrownBy(() -> runWith(b -> b.entryOverlays(Map.of("ghost_id", overlay))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ghost_id");
    }
}
