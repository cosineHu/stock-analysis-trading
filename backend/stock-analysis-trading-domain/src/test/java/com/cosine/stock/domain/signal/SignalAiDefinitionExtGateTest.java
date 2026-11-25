package com.cosine.stock.domain.signal;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 扩展列白名单门（M140）：{@code parseAndValidate(raw, extFields)} 的截面约束
 * 契约锁——扩展列可引用但仅限「当日截面标量比较」（cross/days&gt;0 是恒 false
 * 的静默死条件，保存/读取时 loud 拒）；白名单外的扩展列照常拒（校验域=求值域）。
 */
class SignalAiDefinitionExtGateTest {

    private static final Set<String> EXT = Set.of("ext_north_flow_net", "ext_pe_custom");

    private static Map<String, Object> cond(String left, String op, Object right) {
        return Map.of("left", left, "op", op, "right", right);
    }

    @Test
    void extLeftScalarComparisonAccepted() {
        var d = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "北向流入",
                "conditions", List.of(cond("ext_north_flow_net", ">", 0))), EXT);
        assertThat(d.conditions()).hasSize(1);
        assertThat(d.conditions().get(0).left()).isEqualTo("ext_north_flow_net");
    }

    @Test
    void extLeftBareNumberRightAccepted() {
        var d = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "阈值",
                "conditions", List.of(Map.of("left", "ext_pe_custom", "op", "<",
                        "right", 30.5, "leftDays", 0, "rightDays", 0))), EXT);
        assertThat(d.conditions().get(0).right()).isEqualTo("30.5");
    }

    @Test
    void extRightFieldReferenceAccepted() {
        var d = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "两列比较",
                "conditions", List.of(Map.of("left", "close", "op", ">",
                        "right", "field:ext_pe_custom"))), EXT);
        assertThat(d.conditions().get(0).right()).isEqualTo("field:ext_pe_custom");
    }

    @Test
    void extLeftBareNameRightGetsFieldPrefix() {
        // 裸名兜底同样覆盖扩展列（normalizeCondition 白名单含 extFields）
        var d = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "裸名兜底",
                "conditions", List.of(Map.of("left", "close", "op", ">",
                        "right", "ext_north_flow_net"))), EXT);
        assertThat(d.conditions().get(0).right()).isEqualTo("field:ext_north_flow_net");
    }

    @Test
    void extLeftWithCrossRejected() {
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "坏条件",
                "conditions", List.of(Map.of("left", "ext_north_flow_net", "op", "cross_up",
                        "right", 0))), EXT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cross");
    }

    @Test
    void extLeftWithDaysOffsetRejected() {
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "坏条件",
                "conditions", List.of(Map.of("left", "ext_north_flow_net", "op", ">",
                        "right", 0, "leftDays", 1))), EXT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("leftDays");
    }

    @Test
    void extRightWithDaysOffsetRejected() {
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "坏条件",
                "conditions", List.of(Map.of("left", "close", "op", ">",
                        "right", "field:ext_pe_custom", "rightDays", 2))), EXT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rightDays");
    }

    @Test
    void unknownExtFieldStillRejected() {
        // 白名单外的扩展列照常拒（校验域=求值域——放进来就是静默死条件）
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "坏条件",
                "conditions", List.of(cond("ext_not_registered", ">", 0))), EXT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("白名单");
    }

    @Test
    void emptyExtWhitelistKeepsLegacyBehavior() {
        // 2-arg 旧签名（ext 空集）逐位同旧：扩展列不可引用
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "坏条件",
                "conditions", List.of(cond("ext_north_flow_net", ">", 0)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("白名单");
    }
}
