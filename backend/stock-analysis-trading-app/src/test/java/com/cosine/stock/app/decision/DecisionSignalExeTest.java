package com.cosine.stock.app.decision;

import com.cosine.stock.app.decision.DecisionSignalExe.DayHL;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 四价触达判定矩阵（[M18-P1] fourPriceBlock 纯静态）：
 * stop 先行 / target 先行 / same_day / 单边 / 无触达键缺 / entry 区间覆盖。
 * 零编造锚点：false 是事实、缺是无数据——无触达键不写 false；同日双触不猜日内序。
 */
class DecisionSignalExeTest {

    private static final double ENTRY = 10.0;
    private static final double STOP = 9.0;
    private static final double T1 = 11.0;
    private static final double T2 = 12.0;

    /** 标准窗口：D1 触 stop → D3 反弹过 t1 → D4 过 t2（先止损后盈利的关键形态）。 */
    @Test
    void stopFirstThenTargetMarksStopThenTarget() {
        List<DayHL> window = List.of(
                new DayHL(1, 10.5, 8.8),    // 触 stop（low 8.8 ≤ 9）
                new DayHL(2, 10.8, 9.6),
                new DayHL(3, 11.4, 10.2),   // 触 t1（high 11.4 ≥ 11）
                new DayHL(4, 12.3, 11.0));  // 触 t2
        Map<String, Object> fp = DecisionSignalExe.fourPriceBlock(
                ENTRY, STOP, T1, T2, window);
        assertThat(fp.get("entry_touched")).isEqualTo(true);
        assertThat(fp.get("stop_hit")).isEqualTo(true);
        assertThat(fp.get("stop_day")).isEqualTo(1);
        assertThat(fp.get("target1_hit")).isEqualTo(true);
        assertThat(fp.get("target1_day")).isEqualTo(3);
        assertThat(fp.get("target2_day")).isEqualTo(4);
        assertThat(fp.get("first_touch")).isEqualTo("stop_then_target");
    }

    /** target 先行：先达标后回踩 stop → target_then_stop（盈利兑现后回撤形态）。 */
    @Test
    void targetFirstMarksTargetThenStop() {
        List<DayHL> window = List.of(
                new DayHL(1, 11.6, 10.4),   // 触 t1
                new DayHL(2, 12.5, 11.2),   // 触 t2
                new DayHL(3, 10.9, 8.7));   // 触 stop
        Map<String, Object> fp = DecisionSignalExe.fourPriceBlock(
                ENTRY, STOP, T1, T2, window);
        assertThat(fp.get("first_touch")).isEqualTo("target_then_stop");
        assertThat(fp.get("stop_day")).isEqualTo(3);
    }

    /** 同日双触：日内先后不可知 → same_day（不猜）。 */
    @Test
    void sameDayTouchMarksSameDay() {
        List<DayHL> window = List.of(
                new DayHL(1, 12.5, 8.5));   // 一日内触 stop 又过 t1/t2（巨震）
        Map<String, Object> fp = DecisionSignalExe.fourPriceBlock(
                ENTRY, STOP, T1, T2, window);
        assertThat(fp.get("stop_hit")).isEqualTo(true);
        assertThat(fp.get("target1_hit")).isEqualTo(true);
        assertThat(fp.get("target2_hit")).isEqualTo(true);
        assertThat(fp.get("stop_day")).isEqualTo(1);
        assertThat(fp.get("first_touch")).isEqualTo("same_day");
    }

    /** 单边：只有 stop 触达（t1 缺参 → 只缺 target 键，不造 false）。 */
    @Test
    void stopOnlyOmitsMissingTargetKeys() {
        List<DayHL> window = List.of(
                new DayHL(1, 10.2, 9.2),
                new DayHL(2, 10.1, 8.9));   // 触 stop
        Map<String, Object> fp = DecisionSignalExe.fourPriceBlock(
                ENTRY, STOP, null, null, window);
        assertThat(fp.get("entry_touched")).isEqualTo(true);
        assertThat(fp.get("stop_hit")).isEqualTo(true);
        assertThat(fp.get("stop_day")).isEqualTo(2);
        assertThat(fp.get("first_touch")).isEqualTo("stop");
        assertThat(fp).doesNotContainKey("target1_hit");   // target1=null → 键缺（不造 false）
        assertThat(fp).doesNotContainKey("target2_hit");
    }

    /** 全无触达：只有 entry_touched 事实 + 无 first_touch 键（不造无事实的键）。 */
    @Test
    void noTouchOmitsAllHitKeys() {
        List<DayHL> window = List.of(
                new DayHL(1, 10.8, 9.5),    // 区间覆盖 entry（9.5 ≤ 10 ≤ 10.8）但无 stop/t 触达
                new DayHL(2, 10.9, 9.4));
        Map<String, Object> fp = DecisionSignalExe.fourPriceBlock(
                ENTRY, STOP, T1, T2, window);
        assertThat(fp.get("entry_touched")).isEqualTo(true);
        assertThat(fp).doesNotContainKey("stop_hit");
        assertThat(fp).doesNotContainKey("target1_hit");
        assertThat(fp).doesNotContainKey("first_touch");
    }

    /** entry 区间覆盖语义：当日区间覆盖 entry 才算触达；跳空越过 = 价格从未到过 → false。 */
    @Test
    void entryTouchIsIntervalCoverageBothDirections() {
        // 区间覆盖：low ≤ entry ≤ high（区域内上破/回落皆触）
        List<DayHL> covering = List.of(new DayHL(1, 10.6, 9.9));
        assertThat(DecisionSignalExe.fourPriceBlock(ENTRY, STOP, T1, T2, covering)
                .get("entry_touched")).isEqualTo(true);
        // 跳空高开运行（low > entry）：价格从未到过 entry → false（不冒充触达）
        List<DayHL> gapUp = List.of(new DayHL(1, 10.6, 10.3));
        assertThat(DecisionSignalExe.fourPriceBlock(ENTRY, STOP, T1, T2, gapUp)
                .get("entry_touched")).isEqualTo(false);
        // 全程在 entry 下方（high < entry）→ false
        List<DayHL> below = List.of(new DayHL(1, 9.8, 9.3));
        assertThat(DecisionSignalExe.fourPriceBlock(ENTRY, STOP, T1, T2, below)
                .get("entry_touched")).isEqualTo(false);
    }
}
