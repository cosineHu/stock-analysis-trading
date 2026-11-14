package com.cosine.stock.signal;

import com.cosine.stock.domain.signal.SignalAiDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AI 信号定义解析/归一/白名单校验（上游 custom_signals_ai.py 直移断言）：
 * 三级 JSON 提取在 app 层（本类收已解析结构），本类覆盖归一化（数值右值
 * 字符串化/裸字段补 field:/偏移缺省 0）与白名单闸门（字段/操作符/偏移界/
 * 条数界/名称缺失）。
 */
class SignalAiDefinitionTest {

    @Test
    void parsesWellFormedDefinition() {
        SignalAiDefinition.Definition d = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "放量上涨",
                "conditions", List.of(
                        Map.of("left", "change_pct", "op", ">", "right", "3",
                                "leftDays", 0, "rightDays", 0))));
        assertThat(d.name()).isEqualTo("放量上涨");
        assertThat(d.conditions()).hasSize(1);
        assertThat(d.conditions().get(0).right()).isEqualTo("3");
        Map<String, Object> asMap = d.conditionsAsMaps().get(0);
        assertThat(asMap.get("leftDays")).isEqualTo(0);
    }

    @Test
    void numericRightNormalizedToStringAndBareFieldFixed() {
        SignalAiDefinition.Definition d = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "测试",
                "conditions", List.of(
                        // 数值右值（AI 常见）→ 字符串化；裸字段名 → field: 前缀补全
                        Map.of("left", "close", "op", ">", "right", 3000, "leftDays", 0),
                        Map.of("left", "volume", "op", ">", "right", "close",
                                "leftDays", 0, "rightDays", 0))));
        assertThat(d.conditions().get(0).right()).isEqualTo("3000");
        assertThat(d.conditions().get(1).right()).isEqualTo("field:close");
        // 缺省偏移归一 0
        assertThat(d.conditions().get(0).leftDays()).isZero();
        assertThat(d.conditions().get(0).rightDays()).isZero();
    }

    @Test
    void rejectsUnknownFieldOperatorAndOutOfBoundsDays() {
        Map<String, Object> base = Map.of("name", "测试", "conditions", List.of(
                Map.of("left", "close", "op", ">", "right", "1", "leftDays", 0)));
        // 字段不在白名单
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "测试", "conditions", List.of(
                        Map.of("left", "ma20", "op", ">", "right", "1", "leftDays", 0)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("白名单");
        // 操作符不在白名单（!= 不在本仓 options 面）
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "测试", "conditions", List.of(
                        Map.of("left", "close", "op", "!=", "right", "1", "leftDays", 0)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("操作符");
        // 偏移越界
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "测试", "conditions", List.of(
                        Map.of("left", "close", "op", ">", "right", "1", "leftDays", 99)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("leftDays");
        // field: 引用未知字段
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "测试", "conditions", List.of(
                        Map.of("left", "close", "op", ">", "right", "field:macd_dea")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("白名单");
    }

    @Test
    void rejectsMissingNameEmptyConditionsAndTooMany() {
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(
                Map.of("conditions", List.of(Map.of("left", "close", "op", ">", "right", "1")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("name");
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of("name", "x", "conditions", List.of())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("conditions");
        // 超过 8 条
        List<Object> many = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            many.add(Map.of("left", "close", "op", ">", "right", String.valueOf(i)));
        }
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(
                Map.of("name", "测试", "conditions", many)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("上限");
    }

    @Test
    void rejectsBooleanRightAndNonMapCondition() {
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "测试", "conditions", List.of(
                        Map.of("left", "close", "op", ">", "right", true)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("布尔");
        assertThatThrownBy(() -> SignalAiDefinition.parseAndValidate(Map.of(
                "name", "测试", "conditions", List.of("not-a-map"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("JSON 对象");
    }

    @Test
    void crossOperatorsInWhitelist() {
        SignalAiDefinition.Definition d = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "上穿",
                "conditions", List.of(
                        Map.of("left", "change_pct", "op", "cross_up", "right", "0",
                                "leftDays", 0, "rightDays", 0))));
        assertThat(d.conditions().get(0).op()).isEqualTo("cross_up");
    }
}
