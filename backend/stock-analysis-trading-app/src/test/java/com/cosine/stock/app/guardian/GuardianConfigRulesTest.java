package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link GuardianConfigRules} 锚：区间不对称（watch 开 (0,1) / retire 半开
 * (0,1]）、联动重置（watch≥retire 双双回 0.2/0.5）、未知键与空 patch 400、
 * 只写变化键。
 */
class GuardianConfigRulesTest {

    private static GuardianConfigRules.GuardianConfig defaults() {
        return GuardianConfigRules.GuardianConfig.DEFAULTS;
    }

    @Test
    void patchMergesOnlyProvidedKeysAndReportsChanged() {
        var result = GuardianConfigRules.patch(defaults(),
                Map.of("guardian_schedule_enabled", true, "guardian_k_max", 3));
        assertThat(result.config().scheduleEnabled()).isTrue();
        assertThat(result.config().kMax()).isEqualTo(3);
        assertThat(result.config().watchPct()).isEqualTo(0.2);
        assertThat(result.changedKeys()).containsExactlyInAnyOrder(
                "guardian_schedule_enabled", "guardian_k_max");
    }

    @Test
    void asymmetricIntervalsOnPatch() {
        // retire=1 合法（半开）；watch=1 非法（开区间）
        assertThat(GuardianConfigRules.patch(defaults(), Map.of("guardian_retire_pct", 1))
                .config().retirePct()).isEqualTo(1.0);
        assertThatThrownBy(() -> GuardianConfigRules.patch(defaults(), Map.of("guardian_watch_pct", 1)))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> GuardianConfigRules.patch(defaults(), Map.of("guardian_watch_pct", 0)))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> GuardianConfigRules.patch(defaults(), Map.of("guardian_retire_pct", 1.5)))
                .isInstanceOf(BizException.class);
        // k_max 越界与布尔伪装
        assertThatThrownBy(() -> GuardianConfigRules.patch(defaults(), Map.of("guardian_k_max", 5)))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> GuardianConfigRules.patch(defaults(), Map.of("guardian_k_max", true)))
                .isInstanceOf(BizException.class);
    }

    @Test
    void watchRetireLinkResetsBothToDefaults() {
        // 合并后 watch >= retire → 双双回 0.2/0.5（上游 preferences.py:840-841 同款）
        var result = GuardianConfigRules.patch(defaults(),
                Map.of("guardian_watch_pct", 0.9));
        assertThat(result.config().watchPct()).isEqualTo(0.2);
        assertThat(result.config().retirePct()).isEqualTo(0.5);
        // retire 拉到等于 watch 也触发（相等即违例）
        var result2 = GuardianConfigRules.patch(defaults(), Map.of("guardian_retire_pct", 0.2));
        assertThat(result2.config().watchPct()).isEqualTo(0.2);
        assertThat(result2.config().retirePct()).isEqualTo(0.5);
    }

    @Test
    void emptyPatchAndUnknownKeyAreRejected() {
        assertThatThrownBy(() -> GuardianConfigRules.patch(defaults(), Map.of()))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> GuardianConfigRules.patch(defaults(),
                Map.of("no_such_key", 1))).isInstanceOf(BizException.class);
    }

    @Test
    void normalizeResetOutOfRangeHistory() {
        // 读取面兜底：历史越界值回默认，watch>=retire 联动重置
        var bad = new GuardianConfigRules.GuardianConfig(false, 1.7, 0.3, 9, 99);
        var fixed = GuardianConfigRules.normalize(bad);
        assertThat(fixed.watchPct()).isEqualTo(0.2);
        assertThat(fixed.retirePct()).isEqualTo(0.3);
        assertThat(fixed.kMax()).isEqualTo(4);
        assertThat(fixed.labMinedSlotLimit()).isEqualTo(10);
        var linked = GuardianConfigRules.normalize(
                new GuardianConfigRules.GuardianConfig(true, 0.8, 0.8, 2, 0));
        assertThat(linked.watchPct()).isEqualTo(0.2);
        assertThat(linked.retirePct()).isEqualTo(0.5);
    }

    @Test
    void toMapUsesSnakeContractKeys() {
        Map<String, Object> m = defaults().toMap();
        assertThat(m.keySet()).containsExactly(
                "guardian_schedule_enabled", "guardian_watch_pct", "guardian_retire_pct",
                "guardian_k_max", "guardian_lab_mined_slot_limit");
        assertThat(m.get("guardian_schedule_enabled")).isEqualTo(false);
        assertThat(new HashMap<>(m)).hasSize(5);
    }
}
