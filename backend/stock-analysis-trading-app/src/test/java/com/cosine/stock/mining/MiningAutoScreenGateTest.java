package com.cosine.stock.mining;

import com.cosine.stock.app.mining.MiningAutoScreenExe;
import com.cosine.stock.app.mining.MiningAutoScreenExe.RankedPool;
import com.cosine.stock.app.mining.MiningAutoScreenExe.ScreenGate;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1 自动初筛纯逻辑证据（票 M4.5-05①；TSP auto_mining.py:50-77 常量/归因
 * 逐字对齐）：SCREEN_GATES 三档阈值、classify 归因逐案（弱 IC/低 IR/不显著/
 * q 超限/样本不足/计算失败/达标 + NaN→null 清洗）、池截断 48 与 |IC|×|IR|
 * 降序。classify/rankPool 为 public static 纯函数（{@code MiningAutoScreenExe}
 * 同包外直测——screen 编排依赖批量检验执行器，纯逻辑面独立保证可测性，
 * 测试包位 com.cosine.stock.mining 随工单路径）。
 */
class MiningAutoScreenGateTest {

    // ─────────────────────────────────────────────── SCREEN_GATES 常量（:50-54）

    @Test
    void screenGatesMatchTspConstants() {
        assertThat(MiningAutoScreenExe.SCREEN_GATES).containsOnlyKeys(
                "exploratory", "balanced", "strict");
        assertThat(MiningAutoScreenExe.SCREEN_GATES.get("exploratory"))
                .isEqualTo(new ScreenGate(0.02, 0.15, 1.5, 0.20));
        assertThat(MiningAutoScreenExe.SCREEN_GATES.get("balanced"))
                .isEqualTo(new ScreenGate(0.02, 0.30, 2.0, 0.10));
        assertThat(MiningAutoScreenExe.SCREEN_GATES.get("strict"))
                .isEqualTo(new ScreenGate(0.03, 0.50, 2.5, 0.05));
        // 池上限与窗口常量（auto_mining.py:28-31）
        assertThat(MiningAutoScreenExe.MAX_AUTO_POOL).isEqualTo(48);
        assertThat(MiningAutoScreenExe.SCREEN_WINDOW_DAYS).isEqualTo(365);
    }

    // ─────────────────────────────────────────────── classify 归因（:57-77）

    @Test
    void classifyFailsOnErrorFirst() {
        // error 最优先（先于一切指标判定），前 40 字符截断
        assertThat(MiningAutoScreenExe.classifyFactor("boom", 0.5, 1.0, 3.0, 0.01,
                gate("exploratory"))).isEqualTo("计算失败 (boom)");
        assertThat(MiningAutoScreenExe.classifyFactor("x".repeat(60), null, null, null, null,
                gate("balanced"))).isEqualTo("计算失败 (" + "x".repeat(40) + ")");
        // 空白 error 不算失败（TSP if item.get("error") 真值语义）
        assertThat(MiningAutoScreenExe.classifyFactor(" ", 0.5, 1.0, 3.0, 0.01,
                gate("exploratory"))).isNull();
    }

    @Test
    void classifyFailsOnMissingIcOrIr() {
        ScreenGate exploratory = gate("exploratory");
        assertThat(MiningAutoScreenExe.classifyFactor(null, null, 1.0, 3.0, 0.01, exploratory))
                .isEqualTo("样本不足 (无有效 IC/IR)");
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, null, 3.0, 0.01, exploratory))
                .isEqualTo("样本不足 (无有效 IC/IR)");
    }

    @Test
    void classifyFailsOnWeakIc() {
        // |IC| = 0.015 < 0.02 → 预测力弱（%.2f 格式，负 IC 取绝对值同判）
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.015, 1.0, 3.0, 0.01,
                gate("exploratory"))).isEqualTo("预测力弱 (|IC|<0.02)");
        assertThat(MiningAutoScreenExe.classifyFactor(null, -0.019, 1.0, 3.0, 0.01,
                gate("balanced"))).isEqualTo("预测力弱 (|IC|<0.02)");
        // 边界：|IC| == 阈值不判弱（< 严格小于）
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.02, 1.0, 3.0, 0.01,
                gate("exploratory"))).isNull();
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.0199, 1.0, 3.0, 0.01,
                gate("strict"))).isEqualTo("预测力弱 (|IC|<0.03)");
    }

    @Test
    void classifyFailsOnLowIr() {
        // |IR| = 0.2 < 0.30（balanced）→ 稳定度低（%.2f 格式）
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 0.2, 3.0, 0.01,
                gate("balanced"))).isEqualTo("稳定度低 (|IR|<0.30)");
        // exploratory 门槛 0.15：同 IR 达标（判据对齐三档放宽）
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 0.2, 3.0, 0.01,
                gate("exploratory"))).isNull();
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, -0.49, 3.0, 0.01,
                gate("strict"))).isEqualTo("稳定度低 (|IR|<0.50)");
    }

    @Test
    void classifyFailsOnMissingOrWeakT() {
        // t 缺失（IC/IR 已达标）→ 样本不足 (无 NW t 值)
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, null, 0.01,
                gate("exploratory"))).isEqualTo("样本不足 (无 NW t 值)");
        // |t| = 1.2 < 1.5 → 不显著（%.1f 格式）
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, 1.2, 0.01,
                gate("exploratory"))).isEqualTo("不显著 (|t|<1.5)");
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, 1.9, 0.01,
                gate("balanced"))).isEqualTo("不显著 (|t|<2.0)");
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, -2.0, 0.01,
                gate("balanced"))).isNull();   // 负 t 绝对值过阈 + q 达标 → 达标
    }

    @Test
    void classifyFailsOnQAboveMax() {
        // q = 0.5 > 0.20 → 多重检验未过（q 缺失按通过——探索档 BH 校正保守）
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, 3.0, 0.5,
                gate("exploratory"))).isEqualTo("多重检验未过 (q>0.20)");
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, 3.0, null,
                gate("exploratory"))).isNull();
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, 3.0, 0.11,
                gate("balanced"))).isEqualTo("多重检验未过 (q>0.10)");
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, 3.0, 0.05,
                gate("strict"))).isNull();   // q == max_q 不超限（> 严格大于）
    }

    @Test
    void classifyCleansNonFiniteToNull() {
        ScreenGate exploratory = gate("exploratory");
        // NaN/Inf 先归 null 再比较（NaN 与任何比较均为 false，会绕过门槛误判达标）
        assertThat(MiningAutoScreenExe.classifyFactor(null, Double.NaN, 1.0, 3.0, 0.01,
                exploratory)).isEqualTo("样本不足 (无有效 IC/IR)");
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, Double.NEGATIVE_INFINITY,
                3.0, 0.01, exploratory)).isEqualTo("样本不足 (无有效 IC/IR)");
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, Double.NaN, 0.01,
                exploratory)).isEqualTo("样本不足 (无 NW t 值)");
        // NaN q 清洗为 null → 按通过处理（TSP _finite_or_none 预清洗同语义：
        // q 缺失 = 通过；+Inf 同路归 null，不判超限）
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, 3.0, Double.NaN,
                exploratory)).isNull();
        assertThat(MiningAutoScreenExe.classifyFactor(null, 0.5, 1.0, 3.0,
                Double.POSITIVE_INFINITY, exploratory)).isNull();
    }

    // ─────────────────────────────────────────────── 池排序/截断（:172-174）

    @Test
    void poolSortsByAbsIcTimesAbsIrDescending() {
        List<Map<String, Object>> qualified = new ArrayList<>(List.of(
                qualified("weak", 0.02, 0.15),          // 0.003
                qualified("mid", 0.05, 0.50),           // 0.025
                qualified("strong", 0.10, 1.00),        // 0.1
                qualified("same", -0.05, -0.50)));      // 0.025（负值取绝对值，与 mid 并列）
        RankedPool ranked = MiningAutoScreenExe.rankPool(qualified, 48);
        assertThat(ranked.pool()).containsExactly("strong", "mid", "same", "weak");
        assertThat(ranked.truncated()).isFalse();
        // 稳定排序：同分保持入参序（mid 先于 same，TSP sorted 稳定语义）
        assertThat(ranked.pool().indexOf("mid")).isLessThan(ranked.pool().indexOf("same"));
    }

    @Test
    void poolTruncatesAtMaxAndFlagsTruncation() {
        List<Map<String, Object>> qualified = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            qualified.add(qualified("f%02d".formatted(i), 0.02 + i * 0.001, 0.2));
        }
        RankedPool ranked = MiningAutoScreenExe.rankPool(qualified, MiningAutoScreenExe.MAX_AUTO_POOL);
        assertThat(ranked.pool()).hasSize(48);
        assertThat(ranked.truncated()).isTrue();
        // 截断保序：前 48 = |IC|×|IR| 降序（f49 分最高，f00 最低被截去）
        assertThat(ranked.pool().getFirst()).isEqualTo("f49");
        assertThat(ranked.pool()).doesNotContain("f00", "f01");
        // 未达上限不置位
        assertThat(MiningAutoScreenExe.rankPool(qualified.subList(0, 10),
                MiningAutoScreenExe.MAX_AUTO_POOL).truncated()).isFalse();
    }

    @Test
    void poolTreatsNullMetricsAsZeroScore() {
        // ic/ir null 记 0 分（TSP or 0.0 同款），排尾但不抛
        List<Map<String, Object>> qualified = new ArrayList<>(List.of(
                qualified("nullish", null, null),
                qualified("real", 0.05, 0.5)));
        RankedPool ranked = MiningAutoScreenExe.rankPool(qualified, 48);
        assertThat(ranked.pool()).containsExactly("real", "nullish");
    }

    // ─────────────────────────────────────────────── 短类别归并（:80-82）

    @Test
    void shortReasonStripsDetailSuffix() {
        assertThat(MiningAutoScreenExe.shortReason("预测力弱 (|IC|<0.02)")).isEqualTo("预测力弱");
        assertThat(MiningAutoScreenExe.shortReason("计算失败 (boom)")).isEqualTo("计算失败");
        assertThat(MiningAutoScreenExe.shortReason("无括号类别")).isEqualTo("无括号类别");
    }

    // ─────────────────────────────────────────────── 夹具

    private static ScreenGate gate(String profile) {
        return MiningAutoScreenExe.SCREEN_GATES.get(profile);
    }

    /** 达标行夹具（TSP _metric_row 形状子集：factor_name/ic/ir）。 */
    private static Map<String, Object> qualified(String name, Double ic, Double ir) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("factor_name", name);
        row.put("ic", ic);
        row.put("ir", ir);
        return row;
    }
}
