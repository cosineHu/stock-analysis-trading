package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 扩展数据入场过滤条件（M142，上游 {@code entry_inputs.py} ExtensionEntryCondition /
 * EntryFilters 契约移植）：{@code entry_filters} 请求键的结构化形态——市场级与
 * 个股级两通道各一组「表 × 字段 × 操作符 × 阈值」规则。
 *
 * <p>契约（上游 pydantic 同字段集）：{@code {"market":[{table_id,field,op,value}],
 * "stocks":[...]}}；market ≤ 8 / stocks ≤ 16 条；op ∈ {@code > >= < <= == !=
 * contains}（上游 Literal 同集）；字符串长度 1..120 / 1..256 / 1..512；
 * 未知键拒绝（extra="forbid" 同语义）。
 *
 * <p>校验分工：本类只做<b>结构</b>校验（请求解析期 400，连接前预检约定）；
 * 表/字段存在性、dtype-操作符匹配、数值有限性等<b>语义</b>校验在执行期
 * {@link BacktestExtFilterExe} 装门时 loud（策略路径 → 任务终态 FAILED，
 * 上游 _err 同语义；基础回测同步路径 → 400）。
 */
public final class BacktestEntryFilters {

    /** 数值字段操作符（上游 _COMPARISONS 键集）。 */
    public static final Set<String> NUMERIC_OPS = Set.of(">=", ">", "<=", "<", "==", "!=");

    /** 字符串字段操作符（上游 string 分支：contains / == / !=）。 */
    public static final Set<String> STRING_OPS = Set.of("==", "!=", "contains");

    /** 单条规则：{table_id, field, op, value}（snake_case 契约键）。 */
    public record Condition(String tableId, String field, String op, String value) {
    }

    /**
     * 双通道规则集（market = 市场级表×上一交易日分区；stocks = 个股级表×决策日
     * 分区）。不可变；空 = 未启用（{@link #enabled()} false 请求零开销）。
     */
    public record EntryFilters(List<Condition> market, List<Condition> stocks) {

        public EntryFilters {
            market = market == null ? List.of() : List.copyOf(market);
            stocks = stocks == null ? List.of() : List.copyOf(stocks);
        }

        /** true = 任一通道有规则（调用方据此决定是否装门）。 */
        public boolean enabled() {
            return !market.isEmpty() || !stocks.isEmpty();
        }

        /** 契约自述形态（config 负载回显；snake_case 逐键）。 */
        public Map<String, Object> asMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("market", conditionsAsMaps(market));
            out.put("stocks", conditionsAsMaps(stocks));
            return out;
        }

        private static List<Map<String, Object>> conditionsAsMaps(List<Condition> conditions) {
            List<Map<String, Object>> out = new ArrayList<>(conditions.size());
            for (Condition c : conditions) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("table_id", c.tableId());
                m.put("field", c.field());
                m.put("op", c.op());
                m.put("value", c.value());
                out.add(m);
            }
            return out;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private BacktestEntryFilters() {
    }

    /**
     * JSON 串 → 结构校验后的规则集（null/blank → null = 未携带）。
     * 结构越界（op 集/条数/长度/未知键/非对象）400——stream/cancel/体三入口
     * 共用本单点，保证 job key 摘要两端同形。
     */
    public static EntryFilters parse(String json) {
        if (json == null || json.isBlank() || "null".equals(json)) {
            return null;
        }
        JsonNode node;
        try {
            node = JSON.readTree(json);
        } catch (Exception e) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters must be valid JSON: " + e.getMessage());
        }
        return parseNode(node);
    }

    /** 结构化负载（基础回测体直传嵌套对象）→ 同一校验面。 */
    public static EntryFilters parseNode(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (!node.isObject()) {
            throw new BizException(BacktestRequests.ERR_PARAM, "entry_filters must be a JSON object");
        }
        Set<String> allowedKeys = Set.of("market", "stocks");
        List<String> unknown = new ArrayList<>();
        node.fieldNames().forEachRemaining(name -> {
            if (!allowedKeys.contains(name)) {
                unknown.add(name);
            }
        });
        if (!unknown.isEmpty()) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters has unknown keys: " + String.join(", ", unknown));
        }
        return new EntryFilters(
                channel(node.get("market"), "market", 8),
                channel(node.get("stocks"), "stocks", 16));
    }

    /** 单通道解析：缺省空数组（上游 default_factory 同语义）。 */
    private static List<Condition> channel(JsonNode array, String name, int max) {
        if (array == null || array.isNull()) {
            return List.of();
        }
        if (!array.isArray()) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters." + name + " must be an array");
        }
        if (array.size() > max) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters." + name + " allows at most " + max + " conditions");
        }
        List<Condition> out = new ArrayList<>(array.size());
        for (JsonNode item : array) {
            out.add(condition(item, name));
        }
        return List.copyOf(out);
    }

    private static Condition condition(JsonNode item, String channel) {
        if (!item.isObject()) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters." + channel + " conditions must be objects");
        }
        for (String key : new String[]{"table_id", "field", "op", "value"}) {
            JsonNode v = item.get(key);
            if (v == null || !v.isTextual() || v.asText().isBlank()) {
                throw new BizException(BacktestRequests.ERR_PARAM,
                        "entry_filters." + channel + " condition requires text " + key);
            }
        }
        Set<String> allowedKeys = Set.of("table_id", "field", "op", "value");
        List<String> unknown = new ArrayList<>();
        item.fieldNames().forEachRemaining(name -> {
            if (!allowedKeys.contains(name)) {
                unknown.add(name);
            }
        });
        if (!unknown.isEmpty()) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters." + channel + " condition has unknown keys: "
                            + String.join(", ", unknown));
        }
        String tableId = item.get("table_id").asText();
        String field = item.get("field").asText();
        String op = item.get("op").asText();
        String value = item.get("value").asText();
        if (tableId.length() > 120) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters." + channel + " table_id too long (max 120)");
        }
        if (field.length() > 256) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters." + channel + " field too long (max 256)");
        }
        if (value.length() > 512) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters." + channel + " value too long (max 512)");
        }
        if (!NUMERIC_OPS.contains(op) && !STRING_OPS.contains(op)) {
            throw new BizException(BacktestRequests.ERR_PARAM,
                    "entry_filters." + channel + " op must be one of "
                            + ">, >=, <, <=, ==, !=, contains: " + op);
        }
        return new Condition(tableId, field, op, value);
    }
}
