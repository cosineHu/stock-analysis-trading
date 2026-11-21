package com.cosine.stock.app.ai.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * NDJSON 事件契约（TSP {@code app/custom/assistant/__init__.py} 对偶）。
 *
 * <p>回归意义：前端 {@code client.ts} 按 <b>snake_case</b> 逐键取值，而后端另一处
 * {@code /sessions} 用 camelCase——本项目历史上已因「record 落 jsonb 用 accessor 名
 * 序列化」出过同类问题（策略池 Meta）。这里把每个事件的键名逐字锁死。
 */
final class AssistantEventsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void toolCallUsesSnakeCaseCallId() {
        Map<String, Object> event = AssistantEvents.toolCall("c1", "get_stock_quote",
                Map.of("symbol", "600519.SH"));
        assertThat(event).containsEntry("type", "tool_call")
                .containsEntry("call_id", "c1")
                .containsEntry("name", "get_stock_quote");
        assertThat(event).as("不得出现 camelCase").doesNotContainKey("callId");
        assertThat(event.get("args")).isEqualTo(Map.of("symbol", "600519.SH"));
    }

    @Test
    void toolResultUsesElapsedMsSnakeCase() {
        Map<String, Object> event = AssistantEvents.toolResult("c1", "get_stock_quote", true, "1 条", 42L);
        assertThat(event).containsEntry("type", "tool_result")
                .containsEntry("call_id", "c1")
                .containsEntry("ok", true)
                .containsEntry("summary", "1 条")
                .containsEntry("elapsed_ms", 42L);
        assertThat(event).doesNotContainKey("elapsedMs");
    }

    /** M56：charts 非空原样透传、空/缺省键缺（不附空数组）。 */
    @Test
    void toolResultCarriesChartsWhenPresentAndOmitsKeyWhenAbsent() {
        List<Map<String, Object>> charts = List.of(
                Map.of("kind", "daily_kline", "symbol", "600519.SH",
                        "points", List.of(List.of("2026-11-19", 10.0, 11.0, 9.9, 10.5, 1.0))));
        Map<String, Object> withCharts = AssistantEvents.toolResult("c1", "get_stock_daily",
                true, "5 根", 7L, charts);
        assertThat(withCharts).containsEntry("charts", charts);

        assertThat(AssistantEvents.toolResult("c1", "get_stock_daily", true, "5 根", 7L, null))
                .doesNotContainKey("charts");
        assertThat(AssistantEvents.toolResult("c1", "get_stock_daily", true, "5 根", 7L, List.of()))
                .doesNotContainKey("charts");
    }

    @Test
    void actionConfirmCarriesAllFiveKeys() {
        Map<String, Object> event = AssistantEvents.actionConfirm("c1", "add_to_watchlist",
                "加入自选", "将修改你的自选列表", 120);
        assertThat(event).containsEntry("type", "action_confirm")
                .containsEntry("call_id", "c1")
                .containsEntry("name", "add_to_watchlist")
                .containsEntry("label", "加入自选")
                .containsEntry("risk", "将修改你的自选列表")
                .containsEntry("expires_in", 120);
        assertThat(event).doesNotContainKey("expiresIn");
    }

    @Test
    void roundsConfirmShape() {
        Map<String, Object> event = AssistantEvents.roundsConfirm("c2", 100, 120);
        assertThat(event).containsEntry("type", "rounds_confirm")
                .containsEntry("call_id", "c2")
                .containsEntry("reached", 100)
                .containsEntry("expires_in", 120);
    }

    @Test
    void assistantContextUsesSnakeCase() {
        Map<String, Object> event = AssistantEvents.assistantContext("思考内容", "ctx-hash");
        assertThat(event).containsEntry("type", "assistant_context")
                .containsEntry("reasoning_content", "思考内容")
                .containsEntry("reasoning_context", "ctx-hash");
        assertThat(event).doesNotContainKey("reasoningContent");
    }

    @Test
    void errorOmitsHintWhenBlank() {
        assertThat(AssistantEvents.error("no_key", "AI 未配置")).doesNotContainKey("hint");
        assertThat(AssistantEvents.error("no_key", "AI 未配置", "  ")).doesNotContainKey("hint");
        assertThat(AssistantEvents.error("no_key", "AI 未配置", "/settings?tab=ai"))
                .containsEntry("hint", "/settings?tab=ai");
    }

    @Test
    void deltaAndDoneAndNoticeShapes() {
        assertThat(AssistantEvents.delta("你好")).containsEntry("type", "delta")
                .containsEntry("content", "你好");
        assertThat(AssistantEvents.done()).containsExactly(Map.entry("type", "done"));
        assertThat(AssistantEvents.notice("已截断")).containsEntry("type", "notice")
                .containsEntry("message", "已截断");
    }

    /** 心跳行必须是合法 JSON 且 type=ping——前端靠未知类型静默忽略，语法错则整行被丢弃。 */
    @Test
    void pingIsValidSingleLineJson() throws Exception {
        assertThat(AssistantEvents.PING).doesNotContain("\n");
        assertThat(JSON.readTree(AssistantEvents.PING).path("type").asText()).isEqualTo("ping");
    }

    /** line() 必须自带行尾换行：前端按 \n 切行，缺换行会把两个事件粘成一行全部丢弃。 */
    @Test
    void lineEndsWithNewline() {
        String line = AssistantEvents.line(AssistantEvents.delta("x"), JSON);
        assertThat(line).endsWith("\n");
        assertThat(line.chars().filter(c -> c == '\n').count()).isEqualTo(1);
    }

    @Test
    void summarizePrefersErrorOverResult() {
        assertThat(AssistantEvents.summarize(Map.of("ok", false, "error", "上游超时"), 5L))
                .isEqualTo("失败: 上游超时");
        assertThat(AssistantEvents.summarize(Map.of("ok", true, "summary", "3 条"), 5L))
                .isEqualTo("3 条");
        assertThat(AssistantEvents.summarize(Map.of("ok", true, "result", List.of(1, 2, 3)), 7L))
                .isEqualTo("3 条（7ms）");
        assertThat(AssistantEvents.summarize(Map.of("ok", true, "result", Map.of("a", 1)), 7L))
                .isEqualTo("1 个字段（7ms）");
        assertThat(AssistantEvents.summarize(null, 1L)).isEqualTo("无返回");
    }
}
