package com.cosine.stock.domain.signal;

import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 声明式信号求值器（checkpoint §二十一，csg_ 消费面物化）：白名单字段 × 7 操作符
 * 逐窗口布尔——数值/field 引用右值、天数偏移、cross_up/down 前值语义、
 * fail-closed 缺值口径（volume/turnover null → NaN → 条件 false；连板越界
 * 哨兵 -1 → NaN）、多条件「且」。float32 求值口径（F32.cast parity）。
 */
class SignalConditionEvaluatorTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);
    private static final LocalDate D2 = LocalDate.of(2025, 6, 3);
    private static final LocalDate D3 = LocalDate.of(2025, 6, 4);
    private static final LocalDate D4 = LocalDate.of(2025, 6, 5);

    /** 收价序列 10.0 → 9.5 → 10.2 → 10.8（D3 上穿前高，D2 回落）；change_pct 由 close 邻日推导。 */
    private static StrategyWindow window() {
        List<StrategyBar> bars = List.of(
                bar(D1, 10.0, 9.5, 1000.0, 50_000.0, 5.0, 0L),
                bar(D2, 9.5, 9.8, 1200.0, 60_000.0, 5.5, 0L),
                bar(D3, 10.2, 10.0, 2000.0, 90_000.0, 6.0, 1L),
                bar(D4, 10.8, 10.4, 1500.0, 70_000.0, 5.8, 2L));
        return new StrategyWindow("A.SZ", "模拟A", bars);
    }

    /** volMa5 供 vol_ratio 语义（此处不用）；changePct 由测试直填（窗口有前值时求值器不依赖 trend）。 */
    private static StrategyBar bar(LocalDate date, double close, double ma20,
                                   double volume, double amount, double turnover, long limitUps) {
        EnrichedRow row = new EnrichedRow("A.SZ", date, close, close, close, close,
                volume, amount, close, close, close, turnover, limitUps, 0, null);
        TrendBasicIndicators trend = new TrendBasicIndicators(
                null, null, ma20, null, null, null, null, null);
        return new StrategyBar(row, trend, null, null);
    }

    private static SignalAiDefinition.Condition cond(String left, String op, String right,
                                                     int leftDays, int rightDays) {
        return new SignalAiDefinition.Condition(left, op, right, leftDays, rightDays);
    }

    private static SignalAiDefinition.Definition def(SignalAiDefinition.Condition... conditions) {
        return new SignalAiDefinition.Definition("t", List.of(conditions));
    }

    @Test
    void numericThresholdComparisons() {
        StrategyWindow w = window();
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", ">", "10.1", 0, 0)), w)).isTrue();
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", ">", "10.9", 0, 0)), w)).isFalse();
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", ">=", "10.8", 0, 0)), w)).isTrue();
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "<", "10.8", 0, 0)), w)).isFalse();
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "<=", "10.8", 0, 0)), w)).isTrue();
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "==", "10.8", 0, 0)), w)).isTrue();
    }

    @Test
    void fieldRefRightAndDayOffsets() {
        StrategyWindow w = window();
        // close(today) > close(1 日前)：D4 = 10.8 > 10.2 → true
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", ">", "field:close", 0, 1)), w)).isTrue();
        // 偏移左值：close(1 日前)=10.2 < 10.3 → true
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "<", "10.3", 1, 0)), w)).isTrue();
        // 双侧偏移：close(2 日前)=9.5 < close(1 日前)=10.2 → true
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "<", "field:close", 2, 1)), w)).isTrue();
    }

    @Test
    void crossUpAndDownNeedPrevBar() {
        StrategyWindow w = window();
        // change_pct 无 trend 列 → NaN fail-closed（本 fixture trend.changePct=null）
        assertThat(SignalConditionEvaluator.matches(
                def(cond("change_pct", "cross_up", "0", 0, 0)), w)).isFalse();
        // field:ma20 非白名单 → NaN fail-closed（求值器与校验器同一 6 字段面）
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "cross_up", "field:ma20", 0, 0)), w)).isFalse();
        // cross_up close over field:close(1)：closes 10.0→9.5→10.2，D3
        // close(0)=10.2 > close(1)=9.5 且 close(1)=9.5 <= close(2)=10.0 → true
        List<StrategyBar> bars = List.of(
                bar(D1, 10.0, 9.5, 1000.0, 50_000.0, 5.0, 0L),
                bar(D2, 9.5, 9.8, 1200.0, 60_000.0, 5.5, 0L),
                bar(D3, 10.2, 10.0, 2000.0, 90_000.0, 6.0, 0L));
        StrategyWindow w3 = new StrategyWindow("A.SZ", "模拟A", bars);
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "cross_up", "field:close", 0, 1)), w3)).isTrue();
        // cross_down 镜像：closes 10.8→10.9→9.5（先升后破），D3
        // close(0)=9.5 < close(1)=10.9 且 close(1)=10.9 >= close(2)=10.8 → true
        List<StrategyBar> bars2 = List.of(
                bar(D1, 10.8, 10.4, 1000.0, 50_000.0, 5.0, 0L),
                bar(D2, 10.9, 10.3, 1200.0, 60_000.0, 5.5, 0L),
                bar(D3, 9.5, 10.0, 2000.0, 90_000.0, 6.0, 0L));
        StrategyWindow w2 = new StrategyWindow("A.SZ", "模拟A", bars2);
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "cross_down", "field:close", 0, 1)), w2)).isTrue();
        // 窗口不足（cross 需前一根）→ false
        StrategyWindow w1 = new StrategyWindow("A.SZ", "模拟A",
                List.of(bar(D1, 10.0, 9.5, 1000.0, 50_000.0, 5.0, 0L)));
        assertThat(SignalConditionEvaluator.matches(
                def(cond("close", "cross_up", "field:close", 0, 1)), w1)).isFalse();
    }

    @Test
    void failClosedOnMissingValues() {
        StrategyWindow w = window();
        // volume/amount/turnover 有值 → 正常
        assertThat(SignalConditionEvaluator.matches(
                def(cond("volume", ">", "100.0", 0, 0)), w)).isTrue();
        // 未披露（null → NaN）→ false 不补零
        List<StrategyBar> bars = List.of(
                new StrategyBar(new EnrichedRow("A.SZ", D1, 10, 10, 10, 10,
                        null, null, 10, 10, 10, null, 0, 0, null),
                        new TrendBasicIndicators(null, null, null, null, null, null, null, null),
                        null, null));
        StrategyWindow wNull = new StrategyWindow("A.SZ", "模拟A", bars);
        assertThat(SignalConditionEvaluator.matches(
                def(cond("volume", ">", "0.0", 0, 0)), wNull)).isFalse();
        assertThat(SignalConditionEvaluator.matches(
                def(cond("turnover_rate", ">", "0.0", 0, 0)), wNull)).isFalse();
        assertThat(SignalConditionEvaluator.matches(
                def(cond("amount", ">", "0.0", 0, 0)), wNull)).isFalse();
        // 未知字段（白名单外）→ NaN → false（校验器前置兜底）
        assertThat(SignalConditionEvaluator.matches(
                def(cond("ma20", ">", "0.0", 0, 0)), w)).isFalse();
        // 连板越界哨兵 -1 → NaN → false
        assertThat(SignalConditionEvaluator.matches(
                def(cond("consecutive_limit_ups", ">", "0.0", 3, 0)), w)).isFalse();
        // 连板计数当日 2 → true
        assertThat(SignalConditionEvaluator.matches(
                def(cond("consecutive_limit_ups", ">", "0.0", 0, 0)), w)).isTrue();
    }

    @Test
    void multiConditionsAreAnded() {
        StrategyWindow w = window();
        assertThat(SignalConditionEvaluator.matches(def(
                cond("close", ">", "10.0", 0, 0),
                cond("volume", ">", "100.0", 0, 0)), w)).isTrue();
        assertThat(SignalConditionEvaluator.matches(def(
                cond("close", ">", "10.0", 0, 0),
                cond("volume", ">", "9999.0", 0, 0)), w)).isFalse();
        // 空条件组恒 false（parseAndValidate 非空约束的运行期兜底）
        assertThat(SignalConditionEvaluator.matches(
                new SignalAiDefinition.Definition("t", List.of()), w)).isFalse();
    }
}
