package com.cosine.stock.app.ai.research;

import com.cosine.stock.app.strategy.StrategyLibrary;

import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Toolkit;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ResearchTools 护栏单测（票 M6-02）：注册数/超时/截断/异常降级/上下文桥接/归一。
 * 域依赖传 null——单测只触碰护栏与反射注册面；真实数据面走 FlowTest 数据种子。
 */
class ResearchToolsTest {

    private static ResearchTools tools(Duration timeout) {
        return new ResearchTools("tooluser", null, null, null, null, null,
                new StrategyLibrary(), timeout);
    }

    @Test
    void registersExactlySevenToolsWithSnakeCaseNames() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tools(Duration.ofSeconds(1)));
        List<String> names = toolkit.getToolSchemas().stream()
                .map(ToolSchema::getName)
                .collect(Collectors.toList());
        // 吸收矩阵 2026-09-13：×4→×7（+list_strategies/get_strategy_detail，DSA 策略资产；
        // +correlation_analysis，改进项10 EG 协整相关性分析）
        assertThat(names).hasSize(7);
        assertThat(names).allSatisfy(n -> assertThat(n).matches("[a-z][a-z0-9_]*"));
        assertThat(names).containsExactlyInAnyOrder(
                "get_indicators", "run_screener", "run_backtest", "get_factor_ic",
                "list_strategies", "get_strategy_detail", "correlation_analysis");
    }

    @Test
    void guardedReturnsSerializedJsonOnSuccess() {
        String out = tools(Duration.ofSeconds(5)).guarded("t", () -> Map.of("ok", 1, "nested", Map.of("a", "x")));
        assertThat(out).contains("\"ok\":1").contains("\"nested\":{\"a\":\"x\"}");
    }

    @Test
    void guardedTimeoutDegradesToErrorTextWithoutThrowing() {
        long t0 = System.nanoTime();
        String out = tools(Duration.ofMillis(120)).guarded("slow_tool", () -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Map.of("never", true);
        });
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(out).contains("\"tool\":\"slow_tool\"").contains("超时");
        assertThat(elapsedMs).as("超时护栏按 toolTimeout 返回而非等待工具体结束").isLessThan(2_000);
    }

    @Test
    void guardedExceptionDegradesToErrorTextWithoutThrowing() {
        String out = tools(Duration.ofSeconds(5)).guarded("boom_tool", () -> {
            throw new IllegalStateException("配额不足(QUOTA)");
        });
        assertThat(out).contains("\"tool\":\"boom_tool\"").contains("配额不足(QUOTA)");
    }

    @Test
    void truncatePassesThroughWithinLimitAndMarksOverLimit() {
        String small = "{\"a\":1}";
        assertThat(ResearchTools.truncate(small, ResearchTools.MAX_RESULT_BYTES)).isSameAs(small);
        String big = "x".repeat(ResearchTools.MAX_RESULT_BYTES + 100);
        String cut = ResearchTools.truncate(big, ResearchTools.MAX_RESULT_BYTES);
        assertThat(cut).startsWith("x");
        assertThat(cut).endsWith("上限]");
        assertThat(cut.getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(ResearchTools.MAX_RESULT_BYTES + 64);
    }

    @Test
    void truncateDoesNotBreakMultibyteCharacter() {
        // 截断点落在 3 字节中文字符中间时回退到字符边界
        String chinese = "量".repeat(20_000);   // 60_000 字节 > 32KB
        String cut = ResearchTools.truncate(chinese, 1_024);
        assertThat(cut.getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(1_024 + 64);
        assertThat(cut).endsWith("上限]");
    }

    @Test
    void withOwnerBridgesSecurityContextAndCleansUp() {
        ResearchTools t = tools(Duration.ofSeconds(5));
        String inside = t.withOwner(() -> {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            return auth == null ? null : auth.getName();
        });
        assertThat(inside).isEqualTo("tooluser");
        assertThat(SecurityContextHolder.getContext().getAuthentication())
                .as("finally 清理：桥接不泄漏到调用线程")
                .isNull();
    }

    @Test
    void normalizeSymbolAppendsExchangeSuffixForSixDigits() {
        assertThat(ResearchTools.normalizeSymbol("600519")).isEqualTo("600519.SH");
        assertThat(ResearchTools.normalizeSymbol("000001")).isEqualTo("000001.SZ");
        assertThat(ResearchTools.normalizeSymbol("300750")).isEqualTo("300750.SZ");
        assertThat(ResearchTools.normalizeSymbol("600519.SH")).isEqualTo("600519.SH");
        assertThat(ResearchTools.normalizeSymbol(" 600519.SH ")).isEqualTo("600519.SH");
    }

    @Test
    void topSymbolsParsesRowsShapeDefensively() {
        String snapshot = "{\"rows\":[{\"symbol\":\"600519.SH\",\"close\":13.1},"
                + "{\"symbol\":\"000001.SZ\"},{\"symbol\":null},{\"other\":1}]}";
        assertThat(ResearchTools.topSymbols(snapshot, 10))
                .containsExactly("600519.SH", "000001.SZ");
        assertThat(ResearchTools.topSymbols(snapshot, 1)).containsExactly("600519.SH");
        assertThat(ResearchTools.topSymbols("not-json{", 10)).isEmpty();
        assertThat(ResearchTools.topSymbols(null, 10)).isEmpty();
    }
}
