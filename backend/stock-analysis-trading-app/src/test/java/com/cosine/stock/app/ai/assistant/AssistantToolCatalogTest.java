package com.cosine.stock.app.ai.assistant;

import com.cosine.stock.infrastructure.config.DataProperties;

import io.agentscope.core.model.ToolSchema;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/**
 * 工具目录与提示词口径。
 *
 * <p>回归意义（两条都是「说了做不到」类错误）：
 * <ol>
 *   <li>写操作工具若漏登记进 {@code ACTION_META}，执行时<b>不会弹确认卡</b>——
 *       用户以为点了才执行，实际静默改了自选；</li>
 *   <li>{@code SUGGESTS} 若引导到本仓无数据面的能力（财报/板块轮动/扩展数据表；
 *       用户点一下就撞「不支持」，比不提供该引导更糟。</li>
 * </ol>
 */
final class AssistantToolCatalogTest {

    @Test
    void toolSchemasAreNonEmptyWithRequiredFields() {
        List<ToolSchema> schemas = AssistantToolCatalog.schemas();
        assertThat(schemas).isNotEmpty();
        for (var schema : schemas) {
            assertThat(schema.getName()).isNotBlank();
            assertThat(schema.getDescription()).as("%s 需要描述（模型据此选工具）", schema.getName())
                    .isNotBlank();
            assertThat(schema.getParameters()).as("%s 需要 parameters", schema.getName())
                    .containsKey("type").containsKey("properties");
        }
    }

    /** 三个写工具都必须挂确认卡；否则静默执行写操作。 */
    @Test
    void allWriteToolsRequireConfirmation() {
        assertThat(AssistantToolCatalog.ACTION_META)
                .containsOnlyKeys("add_to_watchlist", "create_signal_strategy", "sync_data");
        for (String name : AssistantToolCatalog.ACTION_META.keySet()) {
            assertThat(AssistantToolCatalog.isActionTool(name)).isTrue();
            assertThat(AssistantToolCatalog.schema(name)).as("%s 必须有 schema", name).isNotNull();
            String[] meta = AssistantToolCatalog.ACTION_META.get(name);
            assertThat(meta[0]).as("%s 需要确认卡 label", name).isNotBlank();
            assertThat(meta[1]).as("%s 需要确认卡 risk 说明", name).isNotBlank();
        }
    }

    @Test
    void readToolsAreNotGated() {
        for (String name : List.of("get_stock_quote", "get_stock_daily", "get_market_overview",
                "get_watchlist", "run_strategy", "check_data_coverage")) {
            assertThat(AssistantToolCatalog.isActionTool(name)).as("%s 不应弹确认卡", name).isFalse();
        }
    }

    @Test
    void unknownToolReturnsNullSchema() {
        assertThat(AssistantToolCatalog.schema("nope")).isNull();
    }

    /** 引导语只指向本仓有数据面的能力。 */
    @Test
    void suggestsAvoidUnsupportedDomains() {
        // regime 已落地（M11：RegimeBuilderExe + get_market_regime 工具），从禁词表移除；
        // 财报/板块轮动/扩展数据表仍无数据面，引导语继续禁止。
        List<String> forbidden = List.of("财报", "financials", "板块轮动", "扩展数据表");
        for (Map<String, String> suggest : AssistantToolCatalog.SUGGESTS) {
            assertThat(suggest).containsKeys("id", "group", "label", "prompt");
            String prompt = suggest.get("prompt");
            for (String word : forbidden) {
                assertThat(prompt).as("引导语不得指向未移植能力: %s", word).doesNotContain(word);
            }
        }
    }

    /** suggests 的 id 唯一（前端拿它当 React key）。 */
    @Test
    void suggestIdsAreUnique() {
        List<String> ids = AssistantToolCatalog.SUGGESTS.stream().map(s -> s.get("id")).toList();
        assertThat(ids).doesNotHaveDuplicates();
    }

    // ── 提示词：能力边界必须写明「不做什么」 ─────────────────────────

    @Test
    void systemPromptDeclaresUnsupportedCapabilities() {
        String prompt = AssistantChatExe.systemPrompt(Map.of("page", "选股"));
        // 未接入的能力必须显式声明——否则模型会尝试用别的工具凑答案
        assertThat(prompt).contains("未接入");
        assertThat(prompt).contains("财务报表");
        assertThat(prompt).contains("板块轮动");
        assertThat(prompt).contains("绝不编造数字");
        assertThat(prompt).contains("不构成投资建议");
        assertThat(prompt).contains("选股").as("页面上下文应注入");
    }

    @Test
    void systemPromptWorksWithoutContext() {
        String prompt = AssistantChatExe.systemPrompt(null);
        assertThat(prompt).contains("绝不编造数字");
        assertThat(prompt).doesNotContain("用户当前在");
    }

    // ── 历史截断 ──────────────────────────────────────────────────

    @Test
    void historyTruncationKeepsRecentAndStartsWithUser() {
        List<Map<String, Object>> history = new ArrayList<>();
        // 20 条：user/assistant 交替，截断到 16 条后必须以 user 开头
        for (int i = 0; i < 20; i++) {
            history.add(Map.of("role", i % 2 == 0 ? "user" : "assistant", "content", "m" + i));
        }
        List<Map<String, Object>> truncated = AssistantChatExe.truncateHistory(history);
        assertThat(truncated).hasSizeLessThanOrEqualTo(AssistantChatExe.MAX_HISTORY_MESSAGES);
        assertThat(truncated.get(0).get("role")).as("截断后必须以 user 开头").isEqualTo("user");
    }

    @Test
    void historyDropsBlankAndUnknownRoles() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "system", "content", "不该进来"),
                Map.of("role", "user", "content", "  "),
                Map.of("role", "user", "content", "有效问题"));
        List<Map<String, Object>> kept = AssistantChatExe.truncateHistory(history);
        assertThat(kept).hasSize(1);
        assertThat(kept.get(0).get("content")).isEqualTo("有效问题");
    }

    @Test
    void historyCarriesReasoningContentForAssistant() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "问"),
                Map.of("role", "assistant", "content", "答", "reasoning_content", "思考过程"));
        List<Map<String, Object>> kept = AssistantChatExe.truncateHistory(history);
        assertThat(kept.get(1)).containsEntry("reasoning_content", "思考过程");
    }

    // ── 参数压缩 ──────────────────────────────────────────────────

    @Test
    void compactArgsTruncateLongStrings() {
        String longText = "x".repeat(500);
        Map<String, Object> compact = AssistantChatExe.compactArgs(Map.of("note", longText));
        assertThat(String.valueOf(compact.get("note"))).hasSizeLessThan(150).endsWith("…");
    }

    @Test
    void compactArgsPreserveStructureWithinDepth() {
        Map<String, Object> args = Map.of("conditions",
                List.of(Map.of("left", "close", "op", ">", "right", "field:ma20")));
        Map<String, Object> compact = AssistantChatExe.compactArgs(args);
        assertThat(compact.get("conditions")).isInstanceOf(List.class);
    }

    @Test
    void truncateCountsUtf8Bytes() {
        String chinese = "中".repeat(100);   // 300 bytes
        String truncated = AssistantToolGateway.truncate(chinese, 100);
        assertThat(truncated.getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(103);   // 100 + "…"(3 bytes)
        assertThat(truncated).endsWith("…");
        assertThat(AssistantToolGateway.truncate("short", 100)).isEqualTo("short");
    }

    /** 工具名覆盖：catalog 声明的每个工具都必须有分派分支。 */
    @Test
    void everySchemaIsDispatchable() {
        List<String> dispatchable = Arrays.asList(
                "get_stock_quote", "get_stock_daily", "get_market_overview", "get_indices",
                "get_watchlist", "get_abnormal", "get_lots", "run_strategy",
                "get_factor_values", "check_data_coverage", "get_market_regime",
                "get_regime_history",
                "list_strategies", "get_strategy_detail", "search_research_artifacts",
                "get_backtest_runs",
                "get_signal_stats",
                "add_to_watchlist", "create_signal_strategy", "sync_data");
        List<String> declared = AssistantToolCatalog.schemas().stream()
                .map(ToolSchema::getName).toList();
        assertThat(declared).as("schema 与分派表必须一一对应（漏一个则模型调用即 500）")
                .containsExactlyInAnyOrderElementsOf(dispatchable);
    }

    /** 未知工具走 fail-closed：{@code execute} 返回 ok=false 并带错误文本（不抛到对话流）。 */
    @Test
    void unknownToolFailsClosed() {
        // 所有依赖传 null：dispatch 的 default 分支在任何依赖被触碰前就抛错，
        // 而 guarded() 会把异常收敛成 {ok:false, error}——正是要断言的语义。
        AssistantToolGateway gateway = new AssistantToolGateway("tester", 1L,
                new DataProperties(),
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null);
        Map<String, Object> result = gateway.execute("nope_tool", Map.of());
        assertThat(result).containsEntry("ok", false);
        assertThat(String.valueOf(result.get("error"))).contains("未知工具");
    }
}
