package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * entry_filters 请求面契约锁（M142，上游 entry_inputs.py pydantic 同语义）：
 * 结构校验（op 集/条数上限/字符串长度/未知键/形态）400；缺省 null = 未携带；
 * 契约自述 asMap snake_case 逐键。语义校验（表/字段/dtype）在执行期装门，
 * 由 BacktestExtFilterExeTest 覆盖。
 */
class BacktestEntryFiltersTest {

    private static final String VALID = """
            {"market":[{"table_id":"mkt_north","field":"净流入","op":">","value":"10"}],
             "stocks":[{"table_id":"flow_ts","field":"净流入","op":">=","value":"50"},
                       {"table_id":"concept_ts","field":"板块","op":"contains","value":"半导体"}]}
            """;

    @Test
    void nullBlankAndNullLiteralMeanAbsent() {
        assertThat(BacktestEntryFilters.parse(null)).isNull();
        assertThat(BacktestEntryFilters.parse("")).isNull();
        assertThat(BacktestEntryFilters.parse("  ")).isNull();
        assertThat(BacktestEntryFilters.parse("null")).isNull();
    }

    @Test
    void validTwoChannelFiltersParseWithCounts() {
        BacktestEntryFilters.EntryFilters filters = BacktestEntryFilters.parse(VALID);
        assertThat(filters).isNotNull();
        assertThat(filters.enabled()).isTrue();
        assertThat(filters.market()).hasSize(1);
        assertThat(filters.stocks()).hasSize(2);
        assertThat(filters.market().getFirst().tableId()).isEqualTo("mkt_north");
        assertThat(filters.market().getFirst().op()).isEqualTo(">");
        assertThat(filters.stocks().get(1).op()).isEqualTo("contains");
        assertThat(filters.stocks().get(1).value()).isEqualTo("半导体");
    }

    @Test
    void emptyChannelsParseAsDisabled() {
        BacktestEntryFilters.EntryFilters filters = BacktestEntryFilters.parse("{}");
        assertThat(filters).isNotNull();
        assertThat(filters.enabled()).isFalse();
        assertThat(filters.market()).isEmpty();
        assertThat(filters.stocks()).isEmpty();
    }

    @Test
    void unknownTopLevelKeyRejected() {
        assertThatThrownBy(() -> BacktestEntryFilters.parse(
                "{\"marks\":[]}"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("unknown keys");
    }

    @Test
    void unknownConditionKeyRejected() {
        assertThatThrownBy(() -> BacktestEntryFilters.parse(
                "{\"stocks\":[{\"table_id\":\"t\",\"field\":\"f\",\"op\":\">\",\"value\":\"1\",\"days\":1}]}"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("unknown keys");
    }

    @Test
    void badOperatorRejected() {
        assertThatThrownBy(() -> BacktestEntryFilters.parse(
                "{\"stocks\":[{\"table_id\":\"t\",\"field\":\"f\",\"op\":\"cross_up\",\"value\":\"1\"}]}"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("op must be one of");
    }

    @Test
    void channelCountCapsEnforced() {
        String market9 = "{\"market\":[%s]}".formatted(
                ("{\"table_id\":\"t\",\"field\":\"f\",\"op\":\">\",\"value\":\"1\"},").repeat(8)
                        + "{\"table_id\":\"t\",\"field\":\"f\",\"op\":\">\",\"value\":\"1\"}");
        assertThatThrownBy(() -> BacktestEntryFilters.parse(market9))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("at most 8");
        String stocks17 = "{\"stocks\":[%s]}".formatted(
                ("{\"table_id\":\"t\",\"field\":\"f\",\"op\":\">\",\"value\":\"1\"},").repeat(16)
                        + "{\"table_id\":\"t\",\"field\":\"f\",\"op\":\">\",\"value\":\"1\"}");
        assertThatThrownBy(() -> BacktestEntryFilters.parse(stocks17))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("at most 16");
    }

    @Test
    void lengthBoundsEnforced() {
        String longTable = "t".repeat(121);
        assertThatThrownBy(() -> BacktestEntryFilters.parse(
                "{\"stocks\":[{\"table_id\":\"%s\",\"field\":\"f\",\"op\":\">\",\"value\":\"1\"}]}"
                        .formatted(longTable)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("table_id too long");
        String longValue = "v".repeat(513);
        assertThatThrownBy(() -> BacktestEntryFilters.parse(
                "{\"stocks\":[{\"table_id\":\"t\",\"field\":\"f\",\"op\":\">\",\"value\":\"%s\"}]}"
                        .formatted(longValue)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("value too long");
    }

    @Test
    void missingOrBlankRequiredKeysRejected() {
        assertThatThrownBy(() -> BacktestEntryFilters.parse(
                "{\"stocks\":[{\"table_id\":\"t\",\"field\":\"f\",\"op\":\"=\"}]}"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("value");
        assertThatThrownBy(() -> BacktestEntryFilters.parse(
                "{\"stocks\":[{\"table_id\":\"\",\"field\":\"f\",\"op\":\">\",\"value\":\"1\"}]}"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("table_id");
    }

    @Test
    void malformedShapesRejected() {
        assertThatThrownBy(() -> BacktestEntryFilters.parse("[1,2]"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("must be a JSON object");
        assertThatThrownBy(() -> BacktestEntryFilters.parse("{\"stocks\":\"x\"}"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("must be an array");
        assertThatThrownBy(() -> BacktestEntryFilters.parse("{\"stocks\":[\"> 50\"]}"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("must be objects");
        assertThatThrownBy(() -> BacktestEntryFilters.parse("{not-json"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("valid JSON");
    }

    @Test
    void asMapEchoesSnakeContract() {
        BacktestEntryFilters.EntryFilters filters = BacktestEntryFilters.parse(VALID);
        Map<String, Object> echo = filters.asMap();
        @SuppressWarnings("unchecked")
        Map<String, Object> first = ((List<Map<String, Object>>) echo.get("stocks")).getFirst();
        assertThat(first).containsOnlyKeys("table_id", "field", "op", "value");
        assertThat(first.get("table_id")).isEqualTo("flow_ts");
    }
}
