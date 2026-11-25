package com.cosine.stock.domain.signal;

import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * overlay 扩展列条件（M140）契约锁：{@code of(overrides, extFields)} 白名单
 * 并入后——扩展列条件经 {@link SignalConditionEvaluator.ExtValues} 值源取当日
 * 截面值；值源缺格 NaN → fail-closed 否决；{@code extColumns()} 供调用方判定
 * 装载必要性（无引用 = 不付装载成本，逐位同旧）。
 */
class EntryOverlayExtTest {

    private static final LocalDate D3 = LocalDate.of(2025, 6, 4);
    private static final LocalDate D4 = LocalDate.of(2025, 6, 5);

    private static StrategyWindow window() {
        List<StrategyBar> bars = List.of(
                bar(D3, 10.2, 2000.0),
                bar(D4, 10.8, 1500.0));
        return new StrategyWindow("A.SZ", "模拟A", bars);
    }

    private static StrategyBar bar(LocalDate date, double close, double volume) {
        EnrichedRow row = new EnrichedRow("A.SZ", date, close, close, close, close,
                volume, volume * 50, close, close, close, 5.0, 0, 0, null);
        TrendBasicIndicators trend = new TrendBasicIndicators(
                null, null, null, null, null, null, null, null);
        return new StrategyBar(row, trend, null, null);
    }

    /** 标的 A.SZ 扩展截面：ext_north_flow_net = 3.5；其余列缺格。 */
    private static SignalConditionEvaluator.ExtValues extOfA() {
        return column -> "ext_north_flow_net".equals(column) ? 3.5 : Double.NaN;
    }

    @Test
    void extConditionVetoesEntryWhenValueBelowThreshold() {
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "ext_north_flow_net", "op", ">", "right", "5"))),
                Set.of("ext_north_flow_net"));
        assertThat(gate.extColumns()).containsExactly("ext_north_flow_net");
        StrategySignal hit = StrategySignal.of(true, false);
        StrategySignal vetoes = gate.andEntry(window(), hit, extOfA());
        assertThat(vetoes.hit()).isFalse();
        assertThat(vetoes).isNotSameAs(hit);
    }

    @Test
    void extConditionPassesEntryWhenValueAboveThreshold() {
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "ext_north_flow_net", "op", ">", "right", "3"))),
                Set.of("ext_north_flow_net"));
        StrategySignal hit = StrategySignal.of(true, false);
        assertThat(gate.andEntry(window(), hit, extOfA())).isSameAs(hit);
    }

    @Test
    void missingExtValueFailsClosedToVeto() {
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "ext_north_flow_net", "op", ">", "right", "3"))),
                Set.of("ext_north_flow_net"));
        StrategySignal hit = StrategySignal.of(true, false);
        // 值源缺格（分区缺席/非数值）→ NaN → 条件 false → 否决（不补零）
        assertThat(gate.andEntry(window(), hit,
                column -> Double.NaN).hit()).isFalse();
        // MISSING 恒等源同样否决
        assertThat(gate.andEntry(window(), hit,
                SignalConditionEvaluator.ExtValues.MISSING).hit()).isFalse();
    }

    @Test
    void mixedQuoteAndExtConditionsRequireBoth() {
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "volume", "op", ">", "right", "1000"),
                Map.of("left", "ext_north_flow_net", "op", ">", "right", "3"))),
                Set.of("ext_north_flow_net"));
        StrategySignal hit = StrategySignal.of(true, false);
        // D4 volume 1500 > 1000 且 ext 3.5 > 3 → 全过（同一实例透传）
        assertThat(gate.andEntry(window(), hit, extOfA())).isSameAs(hit);
        // ext 缺格 → 整组 false → 否决（且语义）
        assertThat(gate.andEntry(window(), hit,
                SignalConditionEvaluator.ExtValues.MISSING).hit()).isFalse();
    }

    @Test
    void extRightFieldReferenceEvaluatedFromSource() {
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", ">", "right", "field:ext_close_proxy"))),
                Set.of("ext_close_proxy"));
        assertThat(gate.extColumns()).containsExactly("ext_close_proxy");
        StrategySignal hit = StrategySignal.of(true, false);
        // D4 close 10.8 > ext_close_proxy 10.0 → 放行
        assertThat(gate.andEntry(window(), hit,
                column -> "ext_close_proxy".equals(column) ? 10.0 : Double.NaN))
                .isSameAs(hit);
        // ext_close_proxy 11.0 → 否决
        assertThat(gate.andEntry(window(), hit,
                column -> "ext_close_proxy".equals(column) ? 11.0 : Double.NaN).hit())
                .isFalse();
    }

    @Test
    void quoteOnlyOverlayHasEmptyExtColumns() {
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", ">", "right", "10"))));
        assertThat(gate.extColumns()).isEmpty();
        // 2-arg 旧签名求值逐位同旧
        assertThat(gate.allowsEntry(window())).isTrue();
    }

    @Test
    void extDaysZeroKeepsMinWindowBarsUnchanged() {
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "ext_north_flow_net", "op", ">", "right", "3"))),
                Set.of("ext_north_flow_net"));
        // 扩展列无窗口历史需求：minWindowBars 仍为平条件基线 1
        assertThat(gate.minWindowBars()).isEqualTo(1);
    }
}
