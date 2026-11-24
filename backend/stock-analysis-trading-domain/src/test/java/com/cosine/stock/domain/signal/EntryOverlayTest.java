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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 入场叠加门（M138，TSP overlay_filter 覆盖 → 运行链真语义）的接口契约锁：
 * <ul>
 *   <li><b>未配置恒等</b>——缺席/非 List/空 List → {@code none()}，
 *       {@code andEntry} 恒返回入参<b>同一实例</b>（零分配的机械证明）；</li>
 *   <li><b>AND 只进 entry</b>——命中被否决时 exit/score/note 原样透传；</li>
 *   <li><b>惰性</b>——未命中信号不求值条件（短路次序的契约面）；</li>
 *   <li><b>双层 fail-closed</b>——数据缺值/窗口不足 → false；配置损坏 → 解析时
 *       loud 抛（绝不静默降级为未配置或 deny-all）；</li>
 *   <li><b>窗口供应契约</b>——minWindowBars = max 偏移 + (cross ? 2 : 1)。</li>
 * </ul>
 */
class EntryOverlayTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);
    private static final LocalDate D2 = LocalDate.of(2025, 6, 3);
    private static final LocalDate D3 = LocalDate.of(2025, 6, 4);
    private static final LocalDate D4 = LocalDate.of(2025, 6, 5);

    /** 收价 10.0 → 9.5 → 10.2 → 10.8；volume 1000→1200→2000→1500（D3 放量、D4 缩量）。 */
    private static StrategyWindow window() {
        List<StrategyBar> bars = List.of(
                bar(D1, 10.0, 9.5, 1000.0, 50_000.0, 5.0, 0L),
                bar(D2, 9.5, 9.8, 1200.0, 60_000.0, 5.5, 0L),
                bar(D3, 10.2, 10.0, 2000.0, 90_000.0, 6.0, 1L),
                bar(D4, 10.8, 10.4, 1500.0, 70_000.0, 5.8, 2L));
        return new StrategyWindow("A.SZ", "模拟A", bars);
    }

    private static StrategyBar bar(LocalDate date, double close, double ma20,
                                   double volume, double amount, double turnover, long limitUps) {
        EnrichedRow row = new EnrichedRow("A.SZ", date, close, close, close, close,
                volume, amount, close, close, close, turnover, limitUps, 0, null);
        TrendBasicIndicators trend = new TrendBasicIndicators(
                null, null, ma20, null, null, null, null, null);
        return new StrategyBar(row, trend, null, null);
    }

    private static Map<String, Object> cond(String left, String op, String right) {
        return Map.of("left", left, "op", op, "right", right);
    }

    @Test
    void unconfiguredShapesAreIdentityElement() {
        assertThat(EntryOverlay.of(null)).isSameAs(EntryOverlay.none());
        assertThat(EntryOverlay.of(Map.of())).isSameAs(EntryOverlay.none());
        assertThat(EntryOverlay.of(Map.of("overlay_filter", List.of())))
                .isSameAs(EntryOverlay.none());
        assertThat(EntryOverlay.of(Map.of("overlay_filter", "close>10")))
                .isSameAs(EntryOverlay.none());
        assertThat(EntryOverlay.of(Map.of("overlay_filter", List.of())).present()).isFalse();
    }

    @Test
    void noneIsIdentityEvenWithNullWindow() {
        StrategySignal hit = StrategySignal.of(true, true);
        assertThat(EntryOverlay.none().andEntry(null, hit)).isSameAs(hit);
    }

    @Test
    void configuredGateVetoesEntryButPassesExitThrough() {
        // D4 close 10.8；门 close > 10.9 → 否决
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", ">", "right", "10.9"))));
        assertThat(gate.present()).isTrue();

        StrategySignal scored = StrategySignal.scored(true, true, 1.0);
        StrategySignal gated = gate.andEntry(window(), scored);
        assertThat(gated.hit()).isFalse();
        assertThat(gated.exit()).isTrue();
        assertThat(gated.score()).isEqualTo(1.0);
    }

    @Test
    void passingGateReturnsSameInstance() {
        // D4 close 10.8 > 10.1 → 门通过 → 原信号同实例（零分配契约面）
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                cond("close", ">", "10.1"))));
        StrategySignal hit = StrategySignal.scored(true, false, 2.0);
        assertThat(gate.andEntry(window(), hit)).isSameAs(hit);
    }

    @Test
    void missSignalSkipsConditionEvaluation() {
        // 未命中：exit-only 信号原样返回（含配置门与 null window——惰性契约）
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                cond("close", ">", "10.1"))));
        StrategySignal miss = StrategySignal.of(false, true);
        assertThat(gate.andEntry(window(), miss)).isSameAs(miss);
        assertThat(gate.andEntry(null, miss)).isSameAs(miss);
    }

    @Test
    void shortWindowFailClosedForCross() {
        // volume cross_up（对前一日）：需 has(1) —— 1 根窗口 → false
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "volume", "op", "cross_up", "right", "field:volume",
                        "leftDays", 0, "rightDays", 1))));
        List<StrategyBar> oneBar = List.of(bar(D4, 10.8, 10.4, 1500.0, 70_000.0, 5.8, 2L));
        StrategyWindow shallow = new StrategyWindow("A.SZ", "模拟A", oneBar);
        assertThat(gate.allowsEntry(shallow)).isFalse();
        assertThat(gate.andEntry(shallow, StrategySignal.of(true, true)).hit()).isFalse();
    }

    @Test
    void crossSemanticMatchesKernel() {
        // 未上穿形态：volume(0)=1500 vs volume(1)=2000 → 条件 false → 门否决
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "volume", "op", "cross_up", "right", "field:volume",
                        "leftDays", 0, "rightDays", 1))));
        assertThat(gate.allowsEntry(window())).isFalse();

        // 真上穿形态（数值右值）：close(0)=10.8 > 10.5 且 close(1)=10.2 ≤ 10.5 → 门放行
        EntryOverlay passGate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", "cross_up", "right", "10.5"))));
        assertThat(passGate.allowsEntry(window())).isTrue();
        assertThat(gate.minWindowBars()).isEqualTo(3);   // max(0,1)+cross(2)=3：cross 需 has(rightDays+1)=has(2)
    }

    @Test
    void andAggregationAllConditionsMustHold() {
        // close>10.1 通过 + turnover<5.5（D4=5.8）不通过 → 整门否决
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                cond("close", ">", "10.1"),
                cond("turnover_rate", "<", "5.5"))));
        assertThat(gate.allowsEntry(window())).isFalse();
    }

    @Test
    void invalidConditionFailsClosedLoudAtParse() {
        // 字段不在白名单 → 解析时抛（不静默未配置、不静默 deny-all）
        assertThatThrownBy(() -> EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "pe", "op", ">", "right", "10")))))
                .isInstanceOf(IllegalArgumentException.class);
        // 操作符不在白名单 → 同
        assertThatThrownBy(() -> EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", "~", "right", "10")))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void numericRightAndMissingDaysNormalize() {
        // 数值右值以 JSON number 给出 + 天数键缺席 → 归一化后正常求值
        EntryOverlay gate = EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", ">", "right", 10.1))));
        assertThat(gate.allowsEntry(window())).isTrue();
        assertThat(gate.minWindowBars()).isEqualTo(1);
    }

    @Test
    void minWindowBarsContract() {
        // 无偏移平条件 → 1；days=60 平条件 → 61；cross@60 → 62；未配置 → 0
        assertThat(EntryOverlay.none().minWindowBars()).isZero();
        assertThat(EntryOverlay.of(Map.of("overlay_filter", List.of(
                cond("close", ">", "1")))).minWindowBars()).isEqualTo(1);
        assertThat(EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", ">", "right", "1", "leftDays", 60))))
                .minWindowBars()).isEqualTo(61);
        assertThat(EntryOverlay.of(Map.of("overlay_filter", List.of(
                Map.of("left", "close", "op", "cross_up", "right", "0.01",
                        "leftDays", 60, "rightDays", 0))))
                .minWindowBars()).isEqualTo(62);
    }
}
