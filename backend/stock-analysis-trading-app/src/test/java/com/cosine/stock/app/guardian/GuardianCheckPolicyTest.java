package com.cosine.stock.app.guardian;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link GuardianCheckPolicy} 逐不变量锚（票03；上游 guardian.py:90-214 +
 * robust_optimizer.py:62-80 逐函数移植的回归防线）。用例含边界：退化恰等于
 * 阈值、硬枯竭 max(3,…) 两分支、incomplete 封顶、baseline≤0 只看绝对底线、
 * k 收敛、等分余数分配。
 */
class GuardianCheckPolicyTest {

    private static final GuardianCheckPolicy.Thresholds T =
            GuardianCheckPolicy.Thresholds.of(0.20, 0.50, 4);

    @Test
    void thresholdsValidateInvariants() {
        assertThatThrownBy(() -> GuardianCheckPolicy.Thresholds.of(0.5, 0.5, 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GuardianCheckPolicy.Thresholds.of(0.1, 1.01, 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GuardianCheckPolicy.Thresholds.of(0.1, 0.5, 1))
                .isInstanceOf(IllegalArgumentException.class);
        // retire=1 合法（半开区间）
        assertThat(GuardianCheckPolicy.Thresholds.of(0.1, 1.0, 4).retirePct()).isEqualTo(1.0);
    }

    @Test
    void softFloorIsDrawdownAwareAndWhitelistClosed() {
        assertThat(GuardianCheckPolicy.objectiveSoftFloor("sharpe")).isEqualTo(0.0);
        assertThat(GuardianCheckPolicy.objectiveSoftFloor("annual_return")).isEqualTo(0.0);
        assertThat(GuardianCheckPolicy.objectiveSoftFloor("max_drawdown")).isEqualTo(-0.30);
        // 白名单外拒绝（mc_*/win_rate 等永不收——spec 关键决定 3）
        assertThatThrownBy(() -> GuardianCheckPolicy.objectiveSoftFloor("mc_maxdd_p50"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GuardianCheckPolicy.objectiveSoftFloor("win_rate"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void degradationIsDirectionAwareAndBaselineZeroGivesNull() {
        assertThat(GuardianCheckPolicy.degradationPct(1.0, 0.8))
                .isCloseTo(0.2, Offset.offset(1e-12));
        // 改进钳为 0（不产生负退化）
        assertThat(GuardianCheckPolicy.degradationPct(1.0, 1.5)).isEqualTo(0.0);
        // 基线 ≤0 失真 → null（只看绝对底线）
        assertThat(GuardianCheckPolicy.degradationPct(0.0, 0.5)).isNull();
        assertThat(GuardianCheckPolicy.degradationPct(-0.2, -0.1)).isNull();
    }

    @Test
    void healthyWhenNoReasons() {
        var v = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 100, 0.95, 100,
                -0.10, T, false, 0);
        assertThat(v.status()).isEqualTo("healthy");
        assertThat(v.reasons()).isEmpty();
        assertThat(v.degradationPct()).isCloseTo(0.05,
                Offset.offset(1e-9));
    }

    @Test
    void degradationAboveWatchGivesWatchAboveRetireGivesRetired() {
        // 退化 0.25 ∈ (0.20, 0.50] → watch
        var watch = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 100, 0.75, 100,
                -0.10, T, false, 0);
        assertThat(watch.status()).isEqualTo("watch");
        assertThat(watch.reasons().getFirst()).contains("超过 20%");
        // 退化恰等于阈值 → 不触发（严格大于）
        var atWatch = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 100, 0.80, 100,
                -0.10, T, false, 0);
        assertThat(atWatch.status()).isEqualTo("healthy");
        // 退化 0.6 > 0.5 → retired
        var retired = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 100, 0.40, 100,
                -0.10, T, false, 0);
        assertThat(retired.status()).isEqualTo("retired");
        // 退化恰等于 retire 阈值 → watch（不是 retired）
        var atRetire = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 100, 0.50, 100,
                -0.10, T, false, 0);
        assertThat(atRetire.status()).isEqualTo("watch");
    }

    @Test
    void hardDroughtUsesMaxOf3And10PctAndCanRetire() {
        // 基线 20 笔 → 硬底线 max(3, 2)=3；本轮 2 笔 → 枯竭可退役
        var drought = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 20, 1.0, 2,
                -0.05, T, false, 0);
        assertThat(drought.status()).isEqualTo("retired");
        assertThat(drought.reasons().getFirst()).contains("交易数枯竭");
        // 基线 200 笔 → 硬底线 20；本轮 19 → 退役
        assertThat(GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 200, 1.0, 19,
                -0.05, T, false, 0).status()).isEqualTo("retired");
        // 本轮 3 笔 = 恰达底线 → 不枯竭；但也 < 1/3 软线（66）→ watch 软底线理由
        var atFloor = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 200, 1.0, 20,
                -0.05, T, false, 0);
        assertThat(atFloor.status()).isEqualTo("watch");
        assertThat(atFloor.reasons().stream().anyMatch(r -> r.contains("1/3"))).isTrue();
    }

    @Test
    void incompleteDataCapsAtWatchNeverRetires() {
        // 退化超 retire + 段缺失 → 封顶 watch
        var capped = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 100, 0.2, 100,
                -0.10, T, true, 1);
        assertThat(capped.status()).isEqualTo("watch");
        assertThat(capped.incompleteData()).isTrue();
        assertThat(capped.reasons().stream().anyMatch(r -> r.contains("1 个验证段回测失败")))
                .isTrue();
        // 硬枯竭 + incomplete 同样封顶 watch（残缺时的"枯竭"可能是数据问题）
        var droughtCapped = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 100, 1.0, 2,
                null, T, true, 2);
        assertThat(droughtCapped.status()).isEqualTo("watch");
    }

    @Test
    void softFloorsOnlyWatch() {
        // 基线 ≤0（pct=null 只看绝对底线）+ 得分击穿软底线 → watch：
        // 正基线下软底线命中必然伴随 >100% 退化先走 retired（degradation 用例已覆盖）
        var score = GuardianCheckPolicy.evaluateCheck("sharpe", -0.1, 100, -0.5, 100,
                -0.10, T, false, 0);
        assertThat(score.status()).isEqualTo("watch");
        assertThat(score.degradationPct()).isNull();
        assertThat(score.reasons().stream().anyMatch(r -> r.contains("软底线"))).isTrue();
        // 回撤目标：软底线 = -0.30；current=-0.45 击穿 → watch（基线 -0.20 ≤0，
        // 无退化百分比，仅绝对底线面）
        var dd = GuardianCheckPolicy.evaluateCheck("max_drawdown", -0.20, 100, -0.45,
                100, -0.45, T, false, 0);
        assertThat(dd.status()).isEqualTo("watch");
        assertThat(dd.reasons().stream().anyMatch(r -> r.contains("软底线"))).isTrue();
        // 最差段回撤差于 -0.30 → watch 理由
        var worst = GuardianCheckPolicy.evaluateCheck("sharpe", 1.0, 100, 1.0, 100,
                -0.35, T, false, 0);
        assertThat(worst.status()).isEqualTo("watch");
        assertThat(worst.reasons().stream().anyMatch(r -> r.contains("最差段回撤"))).isTrue();
    }

    @Test
    void planNewDataWindowRequiresMinFreshDays() {
        List<LocalDate> partitions = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            partitions.add(LocalDate.of(2026, 1, 1).plusDays(i));
        }
        var window = GuardianCheckPolicy.planNewDataWindow(partitions,
                LocalDate.of(2026, 1, 1), 30);
        // 基线日之后的新交易日 29 个（1/2..1/30）→ 不足跳过
        assertThat(window).isNull();
        var ok = GuardianCheckPolicy.planNewDataWindow(partitions,
                LocalDate.of(2025, 12, 31), 30);
        assertThat(ok).isNotNull();
        assertThat(ok.start()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(ok.end()).isEqualTo(LocalDate.of(2026, 1, 30));
    }

    @Test
    void chooseKFallsBackFromKMaxAndFailsWhenTooShort() {
        // 2026-01-01 → 2026-04-30：120 自然日 → k=4 段需 56 天，k 可到 4
        var start = LocalDate.of(2026, 1, 1);
        var end = LocalDate.of(2026, 4, 30);
        assertThat(GuardianCheckPolicy.chooseK(start, end, 4)).isEqualTo(4);
        // 42 天：k=4 需 56 不够、k=3 需 42 恰好 → 3
        var end42 = start.plusDays(41);
        assertThat(GuardianCheckPolicy.chooseK(start, end42, 4)).isEqualTo(3);
        // 27 天：k=2 需 28 不够 → 抛（调用方 skip）
        var end27 = start.plusDays(26);
        assertThatThrownBy(() -> GuardianCheckPolicy.chooseK(start, end27, 4))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void splitWindowsDividesEquallyWithRemainderToFront() {
        // 42 天 / 3 段 = 14 整除（MIN_SEGMENT_DAYS=14 → 3 段需 ≥42 天）：段连续无缝
        var windows = GuardianCheckPolicy.splitWindows(LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 11), 3);
        assertThat(windows).hasSize(3);
        assertThat(windows.get(0).start()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(windows.get(0).end()).isEqualTo(LocalDate.of(2026, 1, 14));
        assertThat(windows.get(1).start()).isEqualTo(LocalDate.of(2026, 1, 15));
        assertThat(windows.get(2).end()).isEqualTo(LocalDate.of(2026, 2, 11));
        // 余数进前段：43 天 / 3 = 15+14+14
        var remainder = GuardianCheckPolicy.splitWindows(LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 12), 3);
        assertThat(ChronoUnit.DAYS.between(
                remainder.get(0).start(), remainder.get(0).end()) + 1).isEqualTo(15);
        assertThat(ChronoUnit.DAYS.between(
                remainder.get(2).start(), remainder.get(2).end()) + 1).isEqualTo(14);
        // 太短拒绝（29 天 / 3 段需 42 天）
        assertThatThrownBy(() -> GuardianCheckPolicy.splitWindows(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 29), 3))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void robustScoreIsMedianWorstBlendAndDishonestSegmentsSink() {
        var r = GuardianCheckPolicy.robustScore(Arrays.asList(1.0, 2.0, 3.0, null, Double.NaN));
        // 有限段 [1,2,3]：median=2, worst=1 → 0.6*2+0.4*1=1.6；spread=2
        assertThat(r.median()).isEqualTo(2.0);
        assertThat(r.worst()).isEqualTo(1.0);
        assertThat(r.score()).isEqualTo(1.6);
        assertThat(r.spread()).isEqualTo(2.0);
        // 全缺失 → 全 null + score=-Infinity（落档前清洗为 null；List.of 不收
        // null 元素，用 Arrays.asList）
        var none = GuardianCheckPolicy.robustScore(Arrays.asList(null, Double.NaN));
        assertThat(none.median()).isNull();
        assertThat(none.score()).isNegative();
        assertThat(none.score()).isEqualTo(Double.NEGATIVE_INFINITY);
        // 偶数段中位数取均值
        var even = GuardianCheckPolicy.robustScore(List.of(1.0, 2.0));
        assertThat(even.median()).isEqualTo(1.5);
    }

    @Test
    void consecutiveWatchCountsTrailingWatchWithoutError() {
        List<Map<String, Object>> checks = new ArrayList<>();
        checks.add(check("watch", null));
        checks.add(check("watch", null));
        checks.add(check("healthy", null));
        assertThat(GuardianCheckPolicy.consecutiveWatch(checks)).isZero();
        checks.add(check("watch", null));
        assertThat(GuardianCheckPolicy.consecutiveWatch(checks)).isEqualTo(1);
        checks.add(check("watch", "上游异常"));
        // 带 error 的 watch 打断连续计数
        assertThat(GuardianCheckPolicy.consecutiveWatch(checks)).isZero();
        checks.removeLast();
        assertThat(GuardianCheckPolicy.consecutiveWatch(checks)).isEqualTo(1);
        checks.add(check("watch", null));
        assertThat(GuardianCheckPolicy.consecutiveWatch(checks)).isEqualTo(2);
    }

    private static final AtomicLong SEQ =
            new AtomicLong();

    private static Map<String, Object> check(String verdict, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("checked_at", Instant.now().plusSeconds(SEQ.incrementAndGet()).toString());
        m.put("verdict", verdict);
        m.put("error", error);
        return m;
    }
}
