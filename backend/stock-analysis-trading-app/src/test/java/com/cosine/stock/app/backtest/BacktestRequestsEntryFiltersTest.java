package com.cosine.stock.app.backtest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * entry_filters 三入口归一锁（M142）：stream Query（JSON 串）/ /strategy/run 体
 * （嵌套对象 → fromBody 序列化回串）/ cancel qs——同一解析单点，job key 摘要
 * 两端同形（TSP raw += json.dumps 同位）；坏结构连接前 400。
 */
class BacktestRequestsEntryFiltersTest {

    private static final String FILTERS_JSON =
            "{\"stocks\":[{\"table_id\":\"flow_ts\",\"field\":\"净流入\",\"op\":\">\",\"value\":\"50\"}]}";

    @Test
    void fromQueryCarriesEntryFiltersIntoRecord() {
        BacktestRequests.StrategyParams params = BacktestRequests.fromQuery(Map.of(
                "strategy_id", "consecutive_limit_ups",
                "entry_filters", FILTERS_JSON));
        assertThat(params.entryFiltersJson()).isEqualTo(FILTERS_JSON);
        var parsed = BacktestEntryFilters.parse(params.entryFiltersJson());
        assertThat(parsed.enabled()).isTrue();
        assertThat(parsed.stocks().getFirst().tableId()).isEqualTo("flow_ts");
    }

    @Test
    void fromQueryAbsentEntryFiltersStaysNull() {
        BacktestRequests.StrategyParams params = BacktestRequests.fromQuery(
                Map.of("strategy_id", "consecutive_limit_ups"));
        assertThat(params.entryFiltersJson()).isNull();
    }

    @Test
    void fromBodyNormalizesNestedObjectToJsonString() {
        // 体侧嵌套对象（HTTP JSON 自然形态）→ 序列化回串（与 stream Query 形态归一）
        BacktestRequests.StrategyParams params = BacktestRequests.fromBody(Map.of(
                "strategy_id", "consecutive_limit_ups",
                "entry_filters", Map.of("stocks", List.of(Map.of(
                        "table_id", "flow_ts", "field", "净流入", "op", ">", "value", "50")))));
        var parsed = BacktestEntryFilters.parse(params.entryFiltersJson());
        assertThat(parsed).isNotNull();
        assertThat(parsed.stocks().getFirst().field()).isEqualTo("净流入");
        // canonical key 含 filters（不同过滤不同 job——cancel 侧同口径两端同形）
        assertThat(BacktestRequests.canonicalKeyPayload(params))
                .contains("净流入");
    }

    @Test
    void fromBodyStringEntryFiltersPassesThroughVerbatim() {
        BacktestRequests.StrategyParams params = BacktestRequests.fromBody(Map.of(
                "strategy_id", "consecutive_limit_ups",
                "entry_filters", FILTERS_JSON));
        assertThat(params.entryFiltersJson()).isEqualTo(FILTERS_JSON);
    }

    @Test
    void badStructureRejectedAtParseTime() {
        // 坏 op → 400（连接前预检约定，stream/cancel/体三入口共用单点）
        assertThatThrownBy(() -> BacktestRequests.fromQuery(Map.of(
                "strategy_id", "consecutive_limit_ups",
                "entry_filters", "{\"stocks\":[{\"table_id\":\"t\",\"field\":\"f\",\"op\":\"≈\",\"value\":\"1\"}]}")))
                .isInstanceOf(com.alibaba.cola.exception.BizException.class);
    }

    @Test
    void cancelSideReserializesSameKeyWithFilters() {
        // cancel 体 {qs} 回传 stream 查询串 → 两端解析同 job key（含 filters 尾缀）
        String qs = "strategy_id=consecutive_limit_ups&entry_filters="
                + java.net.URLEncoder.encode(FILTERS_JSON, java.nio.charset.StandardCharsets.UTF_8);
        BacktestRequests.StrategyParams fromStream = BacktestRequests.fromQuery(Map.of(
                "strategy_id", "consecutive_limit_ups", "entry_filters", FILTERS_JSON));
        BacktestRequests.StrategyParams fromCancel = BacktestRequests.fromQs(qs);
        assertThat(BacktestRequests.canonicalKeyPayload(fromCancel))
                .isEqualTo(BacktestRequests.canonicalKeyPayload(fromStream));
    }
}
