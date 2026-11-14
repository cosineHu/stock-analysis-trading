package com.cosine.stock.rps;

import com.cosine.stock.domain.rps.RpsSignals;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 轮动信号预计算（上游 _compute_rotation_signals 直移断言）：五族分类阈值、
 * ranks 左老右新、缺失日按日期归位补 999（#186：一律追加会把新晋读成退潮）、
 * TOP_N 截断与各族排序。
 */
class RpsSignalsTest {

    private static Map<String, List<RpsSignals.Cell>> columns(String date, Object... namePctPairs) {
        List<RpsSignals.Cell> col = new ArrayList<>();
        for (int i = 0; i + 1 < namePctPairs.length; i += 2) {
            col.add(new RpsSignals.Cell(String.valueOf(namePctPairs[i]),
                    Double.parseDouble(String.valueOf(namePctPairs[i + 1]))));
        }
        Map<String, List<RpsSignals.Cell>> out = new LinkedHashMap<>();
        out.put(date, col);
        return out;
    }

    @SafeVarargs
    private static Map<String, List<RpsSignals.Cell>> merge(Map<String, List<RpsSignals.Cell>>... maps) {
        Map<String, List<RpsSignals.Cell>> out = new LinkedHashMap<>();
        for (Map<String, List<RpsSignals.Cell>> m : maps) {
            out.putAll(m);
        }
        return out;
    }

    @Test
    void persistentLeaderTopThreeEveryDay() {
        // 3 日矩阵：主线概念每日第 1（col 降序即输入序），ranks = [1,1,1] 左老右新
        Map<String, List<RpsSignals.Cell>> cols = merge(
                columns("2026-01-01", "主线", 0.05, "杂鱼", 0.01),
                columns("2026-01-02", "主线", 0.06, "杂鱼", 0.02),
                columns("2026-01-03", "主线", 0.07, "杂鱼", 0.03));
        RpsSignals.Families f = RpsSignals.compute(
                List.of("2026-01-03", "2026-01-02", "2026-01-01"), cols);
        // 杂鱼每日第 2 也满足「近期稳居前 10」——主线族按 avgRank 升序，主线第 1 在前
        assertThat(f.persistentLeaders()).hasSize(2);
        RpsSignals.SignalItem leader = f.persistentLeaders().get(0);
        assertThat(leader.name()).isEqualTo("主线");
        assertThat(leader.ranks()).containsExactly(1, 1, 1);
        assertThat(leader.avgRank()).isEqualTo(1.0);
        assertThat(leader.rankStd()).isEqualTo(0.0);
        // 机构特征：std=0 ≤5 且 avg ≤20 → 两成员同入机构族
        assertThat(f.institutional()).extracting(RpsSignals.SignalItem::name)
                .containsExactly("主线", "杂鱼");
    }

    @Test
    void missingDaysPlacedAtTheirDateNotAppended() {
        // 4 日窗口，成员只在最近 2 日上榜（前 2 日缺席）→ ranks [999,999,1,1]：
        // 近 3 日均排 (999+1+1)/3≈336? 不对——最近 3 日 = [999,1,1] → recent_avg 大，
        // 但若缺席被追加到末尾会被读成退潮；按日期归位后 latest_rank=1 ≤10、
        // recent_avg=336 >10 → 不入主线（上游口径：近期未稳居前排不算主线）
        Map<String, List<RpsSignals.Cell>> cols = merge(
                columns("d1", "别的", 0.05),
                columns("d2", "别的", 0.05),
                columns("d3", "新晋", 0.09, "别的", 0.05),
                columns("d4", "新晋", 0.09, "别的", 0.05));
        RpsSignals.Families f = RpsSignals.compute(List.of("d4", "d3", "d2", "d1"), cols);
        // ranks 归位验证：缺席日按日期补 999（不是追加成 [1,1,999,999]）。
        // 缺席占位使 earliest=999>30、latest=1 → 按上游阈值落入「新晋」族（jump 巨大），
        // 但绝不能落入「退潮」（缺席≠滑落——#186 语义核心）
        RpsSignals.SignalItem item = Stream.of(
                        f.rising(), f.fading(), f.persistentLeaders(),
                        f.institutional(), f.hotMoney())
                .flatMap(List::stream)
                .filter(s -> s.name().equals("新晋")).findFirst().orElseThrow();
        assertThat(item.ranks()).containsExactly(999, 999, 1, 1);
        assertThat(f.fading()).extracting(RpsSignals.SignalItem::name)
                .doesNotContain("新晋");
    }

    @Test
    void risingRequiresEarlyBehindAndBigJump() {
        Map<String, List<RpsSignals.Cell>> cols = merge(
                columns("d1", "目标", 0.01),
                columns("d2", "目标", 0.02),
                columns("d3", "目标", 0.03));
        // 目标每日第 1：earliest=1 不满足 >30 → 不入新晋
        RpsSignals.Families f = RpsSignals.compute(List.of("d3", "d2", "d1"), cols);
        assertThat(f.rising()).isEmpty();
    }

    @Test
    void risingDetectedWithRankJump() {
        // d1..d4：目标从第 40 名升到第 5 名（jump 35 ≥20，earliest>30，latest≤20）
        Map<String, List<RpsSignals.Cell>> cols = new LinkedHashMap<>();
        cols.put("d1", rankCol("目标", 40));
        cols.put("d2", rankCol("目标", 30));
        cols.put("d3", rankCol("目标", 20));
        cols.put("d4", rankCol("目标", 5));
        RpsSignals.Families f = RpsSignals.compute(List.of("d4", "d3", "d2", "d1"), cols);
        assertThat(f.rising()).hasSize(1);
        assertThat(f.rising().get(0).name()).isEqualTo("目标");
        assertThat(f.rising().get(0).ranks()).containsExactly(40, 30, 20, 5);
    }

    @Test
    void fadingDetectedOnHighToLowSlide() {
        Map<String, List<RpsSignals.Cell>> cols = new LinkedHashMap<>();
        cols.put("d1", rankCol("退潮股", 3));
        cols.put("d2", rankCol("退潮股", 15));
        cols.put("d3", rankCol("退潮股", 25));
        cols.put("d4", rankCol("退潮股", 40));
        RpsSignals.Families f = RpsSignals.compute(List.of("d4", "d3", "d2", "d1"), cols);
        assertThat(f.fading()).hasSize(1);
        assertThat(f.fading().get(0).name()).isEqualTo("退潮股");
    }

    @Test
    void hotMoneyDetectedOnHighRankStd() {
        // 41 成员：目标隔日在第 1 与第 41 位间翻转 → ranks [1,41,1,41]，
        // std = 20 ≥ 20（游资特征）；其余成员日间排名漂移 ≤1（std 极小）
        Map<String, List<RpsSignals.Cell>> cols = new LinkedHashMap<>();
        List<String> others = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            others.add("成员" + i);
        }
        for (int d = 0; d < 4; d++) {
            List<RpsSignals.Cell> col = new ArrayList<>();
            if (d % 2 == 0) {
                col.add(new RpsSignals.Cell("游资票", 0.09));
                for (int i = 0; i < 40; i++) {
                    col.add(new RpsSignals.Cell(others.get(i), 0.0001 * (40 - i)));
                }
            } else {
                for (int i = 0; i < 40; i++) {
                    col.add(new RpsSignals.Cell(others.get(i), 0.0001 * (41 - i)));
                }
                col.add(new RpsSignals.Cell("游资票", 0.0001));
            }
            cols.put("d" + (d + 1), col);
        }
        RpsSignals.Families f = RpsSignals.compute(
                List.of("d4", "d3", "d2", "d1"), cols);
        assertThat(f.hotMoney()).extracting(RpsSignals.SignalItem::name)
                .contains("游资票");
    }

    @Test
    void topNCapsEachFamily() {
        // 10 个互不相同排名成员每日 → 全部主线候选（avg ≤10）→ TOP_N=8 截断
        List<RpsSignals.Cell> col = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            col.add(new RpsSignals.Cell("成员" + i, (10 - i) * 0.01));
        }
        Map<String, List<RpsSignals.Cell>> cols = Map.of("d1", col);
        RpsSignals.Families f = RpsSignals.compute(List.of("d1"), cols);
        assertThat(f.persistentLeaders()).hasSize(RpsSignals.TOP_N);
    }

    @Test
    void emptyMatrixYieldsEmptyFamilies() {
        RpsSignals.Families f = RpsSignals.compute(List.of(), Map.of());
        assertThat(f.persistentLeaders()).isEmpty();
        assertThat(f.rising()).isEmpty();
        assertThat(f.fading()).isEmpty();
        assertThat(f.institutional()).isEmpty();
        assertThat(f.hotMoney()).isEmpty();
    }

    /** 构造单成员单列：列内唯一成员排名=1（与输入 pct 无关，排名按索引）。 */
    private static List<RpsSignals.Cell> rankCol(String name, int rank) {
        List<RpsSignals.Cell> col = new ArrayList<>();
        // 放足 rank 个成员，目标排在第 rank 位（索引 rank-1）
        for (int i = 1; i < rank; i++) {
            col.add(new RpsSignals.Cell("填充" + i, 0.0001 * (100 - i)));
        }
        col.add(new RpsSignals.Cell(name, 0.01));
        return col;
    }
}
