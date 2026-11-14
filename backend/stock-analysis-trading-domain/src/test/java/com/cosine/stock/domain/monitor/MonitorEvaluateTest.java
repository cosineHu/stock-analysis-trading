package com.cosine.stock.domain.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 监控求值核心纯单元（票 M3-05）：条件树 AND/OR × op 真值表、NaN≡null、
 * truth 恒 false、cooldown 真值表、date 窗口、direction 门——
 * 另含 S4 对拍：TSP monitor 求值向量静态 fixture
 * （{@code monitor/monitor-evaluate-vectors.json}）逐例断言同结果。
 */
class MonitorEvaluateTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    // ------------------------------------------------- 条件树（AND/OR × op）

    @Test
    void andLogicRequiresAllConditions() {
        assertThat(evaluate(conditionsOf("close", ">", 10, "change_pct", ">", 0),
                "and", row("close", 13.31, "change_pct", 0.0992))).isTrue();
        assertThat(evaluate(conditionsOf("close", ">", 10, "change_pct", "<", 0),
                "and", row("close", 13.31, "change_pct", 0.0992))).isFalse();
    }

    @Test
    void orLogicNeedsAnyCondition() {
        assertThat(evaluate(conditionsOf("close", "<", 10, "change_pct", ">", 0),
                "or", row("close", 13.31, "change_pct", 0.0992))).isTrue();
        assertThat(evaluate(conditionsOf("close", "<", 10, "change_pct", "<", 0),
                "or", row("close", 13.31, "change_pct", 0.0992))).isFalse();
    }

    @Test
    void missingFieldIsFalseNeverZero() {
        // NaN≡null：缺失字段条件判 false（不补零，volume 缺失绝不按 0 比较）
        assertThat(evaluate(conditionsOf("volume", ">", 1000), "and",
                row("close", 13.31))).isFalse();
        // or 语义下缺失条件不拖累其余条件的真实命中（工单语义）
        assertThat(evaluate(List.of(cond("volume", ">", 1000), cond("rsi_14", "<", 30)),
                "or", row("rsi_14", 25.0))).isTrue();
    }

    @Test
    void truthConditionsAlwaysFalse() {
        // 信号列未物化（票03 runtime_warning 已声明）：truth 恒 false，纯 truth 规则不触发
        assertThat(evaluate(conditionsOf("signal_volume_surge", "truth", null), "and",
                row())).isFalse();
        assertThat(evaluate(conditionsOf("signal_ma_golden_5_20", "truth", null), "or",
                row("close", 100.0))).isFalse();
        // 整体规则仍可由阈值条件触发
        assertThat(evaluate(List.of(cond("signal_limit_up", "truth", null),
                cond("rsi_14", "<", 30)), "or", row("rsi_14", 25.0))).isTrue();
        assertThat(evaluate(List.of(cond("signal_limit_up", "truth", null),
                cond("rsi_14", "<", 30)), "and", row("rsi_14", 25.0))).isFalse();
    }

    @Test
    void malformedConditionsFailClosed() {
        assertThat(evaluate(List.of(), "and", row("close", 100.0))).isFalse();
        assertThat(evaluate(conditionsOf("close", "~=", 1), "and", row("close", 100.0))).isFalse();
        assertThat(evaluate(conditionsOf("close", ">", 1), "and", row("close", 100.0))).isTrue();
    }

    // ------------------------------------------------- cooldown 真值表

    @Test
    void cooldownTruthTable() {
        // 首次触发：无登记 → 不冷却
        assertThat(MonitorEvaluate.cooling(null, 1000L, 3600)).isFalse();
        // 冷却窗内
        assertThat(MonitorEvaluate.cooling(1000L, 1000L + 3_599_000L, 3600)).isTrue();
        // 窗口恰好过期 → 可再触发
        assertThat(MonitorEvaluate.cooling(1000L, 1000L + 3_600_000L, 3600)).isFalse();
        // cooldown_seconds=0 恒触发
        assertThat(MonitorEvaluate.cooling(1000L, 2000L, 0)).isFalse();
        assertThat(MonitorEvaluate.cooling(null, 2000L, 0)).isFalse();
        // 非法值按 0（恒触发）
        assertThat(MonitorEvaluate.cooling(1000L, 1100L, -5)).isFalse();
        assertThat(MonitorEvaluate.cooling(1000L, 1100L, "soon")).isFalse();
        // date 族按天键 × 86400
        assertThat(MonitorEvaluate.cooling(1000L, 1000L + 86_399_000L, 86400)).isTrue();
        assertThat(MonitorEvaluate.cooling(1000L, 1000L + 86_400_000L, 86400)).isFalse();
    }

    // ------------------------------------------------- date 窗口

    @Test
    void dateWindowBoundaries() {
        LocalDate remind = LocalDate.of(2026, 8, 30);
        assertThat(MonitorEvaluate.dateInWindow(remind.toString(), 3,
                LocalDate.of(2026, 8, 28))).isTrue();
        assertThat(MonitorEvaluate.dateInWindow(remind.toString(), 3,
                LocalDate.of(2026, 8, 27))).isTrue();   // 恰在左界（含）
        assertThat(MonitorEvaluate.dateInWindow(remind.toString(), 3,
                LocalDate.of(2026, 8, 26))).isFalse();
        assertThat(MonitorEvaluate.dateInWindow(remind.toString(), 3, remind)).isTrue();
        assertThat(MonitorEvaluate.dateInWindow(remind.toString(), 3,
                LocalDate.of(2026, 8, 31))).isFalse();
        assertThat(MonitorEvaluate.dateInWindow(remind.toString(), 0, remind)).isTrue();
        assertThat(MonitorEvaluate.dateInWindow(remind.toString(), 0,
                LocalDate.of(2026, 8, 29))).isFalse();
        // 非法输入 fail-safe
        assertThat(MonitorEvaluate.dateInWindow("not-a-date", 3,
                LocalDate.of(2026, 8, 28))).isFalse();
        assertThat(MonitorEvaluate.dateInWindow(null, 0,
                LocalDate.of(2026, 8, 28))).isFalse();
    }

    // ------------------------------------------------- direction 门

    @Test
    void directionGateFiltersByDayChangeSign() {
        assertThat(MonitorEvaluate.directionGate("up", 0.05)).isTrue();
        assertThat(MonitorEvaluate.directionGate("up", -0.01)).isFalse();
        assertThat(MonitorEvaluate.directionGate("up", Double.NaN)).isFalse();
        assertThat(MonitorEvaluate.directionGate("down", -0.02)).isTrue();
        assertThat(MonitorEvaluate.directionGate("down", 0.01)).isFalse();
        assertThat(MonitorEvaluate.directionGate("down", Double.NaN)).isFalse();
        assertThat(MonitorEvaluate.directionGate("both", -0.5)).isTrue();
        // entry/exit 语义属 strategy 族：price 族不过滤（缺省 direction=entry 可触发）
        assertThat(MonitorEvaluate.directionGate("entry", Double.NaN)).isTrue();
    }

    @Test
    void strategyDirectionAllowsEntryExitSides() {
        assertThat(MonitorEvaluate.strategyDirectionAllows("entry", true)).isTrue();
        assertThat(MonitorEvaluate.strategyDirectionAllows("entry", false)).isFalse();
        assertThat(MonitorEvaluate.strategyDirectionAllows("exit", true)).isFalse();
        assertThat(MonitorEvaluate.strategyDirectionAllows("exit", false)).isTrue();
        assertThat(MonitorEvaluate.strategyDirectionAllows("both", true)).isTrue();
        assertThat(MonitorEvaluate.strategyDirectionAllows("both", false)).isTrue();
    }

    // ------------------------------------------------- S4 对拍（TSP 静态向量）

    @Test
    void tspVectorsReplayedCaseByCase() throws Exception {
        JsonNode root = JSON.readTree(getClass()
                .getResourceAsStream("/monitor/monitor-evaluate-vectors.json"));

        for (JsonNode vector : root.get("conditions")) {
            List<Map<String, Object>> conditions = new ArrayList<>();
            vector.get("conditions").forEach(c -> conditions.add(JSON.convertValue(c, Map.class)));
            Map<String, Double> values = new LinkedHashMap<>();
            vector.get("row").fieldNames().forEachRemaining(field ->
                    values.put(field, vector.get("row").get(field).asDouble()));
            // NumberLookup 契约：缺失字段 NaN（不补零）
            MonitorEvaluate.NumberLookup lookup = field -> values.getOrDefault(field, Double.NaN);
            boolean met = MonitorEvaluate.conditionsMet(conditions,
                    vector.get("logic").asText(), lookup);
            assertThat(met)
                    .as("condition vector %s", vector.get("name").asText())
                    .isEqualTo(vector.get("expected").asBoolean());
        }

        for (JsonNode vector : root.get("dateWindow")) {
            boolean inWindow = MonitorEvaluate.dateInWindow(
                    vector.get("remind_date").isNull() ? null : vector.get("remind_date").asText(),
                    vector.get("lead_days").asText(),
                    LocalDate.parse(vector.get("today").asText()));
            assertThat(inWindow)
                    .as("date vector %s", vector.get("name").asText())
                    .isEqualTo(vector.get("expected").asBoolean());
        }

        for (JsonNode vector : root.get("cooldown")) {
            Long lastFire = vector.get("last_fire_ms").isNull()
                    ? null : vector.get("last_fire_ms").asLong();
            boolean cooling = MonitorEvaluate.cooling(lastFire,
                    vector.get("now_ms").asLong(), vector.get("cooldown_seconds").asText());
            assertThat(cooling)
                    .as("cooldown vector %s", vector.get("name").asText())
                    .isEqualTo(vector.get("cooling").asBoolean());
        }

        for (JsonNode vector : root.get("directionGate")) {
            String change = vector.get("change_pct").asText();
            double changePct = "NaN".equals(change) ? Double.NaN : Double.parseDouble(change);
            boolean allowed = MonitorEvaluate.directionGate(vector.get("direction").asText(),
                    changePct);
            assertThat(allowed)
                    .as("direction vector %s", vector.get("name").asText())
                    .isEqualTo(vector.get("allowed").asBoolean());
        }
    }

    // ------------------------------------------------- 辅助

    private static Map<String, Object> cond(String field, String op, Object value) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", field);
        c.put("op", op);
        c.put("value", value);
        return c;
    }

    private static List<Map<String, Object>> conditionsOf(Object... alternating) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i + 2 < alternating.length + 1; i += 3) {
            out.add(cond(String.valueOf(alternating[i]), String.valueOf(alternating[i + 1]),
                    alternating[i + 2]));
        }
        return out;
    }

    private static MonitorEvaluate.NumberLookup row(Object... alternating) {
        Map<String, Double> values = new LinkedHashMap<>();
        for (int i = 0; i + 1 < alternating.length; i += 2) {
            values.put(String.valueOf(alternating[i]), ((Number) alternating[i + 1]).doubleValue());
        }
        // NumberLookup 契约：缺失字段返回 NaN（不补零、不 null）
        return field -> values.getOrDefault(field, Double.NaN);
    }

    private static boolean evaluate(List<Map<String, Object>> conditions, String logic,
                                    MonitorEvaluate.NumberLookup row) {
        return MonitorEvaluate.conditionsMet(conditions, logic, row);
    }

    @Test
    void truthConditionsEvaluateViaInjectedLookup() {
        // checkpoint §二十一：truth 经 TruthLookup 注入求值——已知信号真/未知信号
        // false；null lookup 退回恒 false 旧口径（conditionsMet 3 参重载已由
        // truthConditionsAlwaysFalse 覆盖）
        MonitorEvaluate.TruthLookup lookup = field ->
                field.equals("csg_high") || field.equals("signal_limit_up");
        assertThat(MonitorEvaluate.conditionsMet(
                conditionsOf("csg_high", "truth", null), "and", row(), lookup)).isTrue();
        assertThat(MonitorEvaluate.conditionsMet(
                conditionsOf("signal_limit_up", "truth", null), "or", row(), lookup)).isTrue();
        assertThat(MonitorEvaluate.conditionsMet(
                conditionsOf("csg_absent", "truth", null), "and", row(), lookup)).isFalse();
        // and 混合：truth 真值 + 阈值不满足 → 整体 false
        assertThat(MonitorEvaluate.conditionsMet(
                List.of(cond("csg_high", "truth", null), cond("close", ">", 999)),
                "and", row("close", 100.0), lookup)).isFalse();
        // or 混合：阈值满足即命中（truth 不拖累其余条件）
        assertThat(MonitorEvaluate.conditionsMet(
                List.of(cond("csg_absent", "truth", null), cond("close", ">", 50)),
                "or", row("close", 100.0), lookup)).isTrue();
    }
}
