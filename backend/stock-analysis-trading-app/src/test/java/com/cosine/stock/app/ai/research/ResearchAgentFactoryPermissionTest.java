package com.cosine.stock.app.ai.research;

import com.cosine.stock.app.strategy.StrategyLibrary;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.tool.Toolkit;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 研究工具面 ALLOW 名单回归（2026-11-18 研究会话空文本终态确诊）：挂
 * permissionContext 后凡未命中 ALLOW 规则的工具走引擎缺省决策 ASK
 * （PermissionEngine.defaultDecisionAsk）→ RequireUserConfirmEvent → 会话
 * 无最终文本终态（「（无文本产出）」7 字符落库）。8ba68ec397 只放行了 MCP
 * 两源、自研 7 工具漏网——09-10 起所有带工具调用的研究轮全部空文本终态
 * （DB 全史零成功工具轮 + 当日活体复现）。修复后名单自 toolkit 全量动态
 * 枚举——本测试锁「注册即放行」不变量：真实 ResearchTools 注册面逐工具断言。
 */
class ResearchAgentFactoryPermissionTest {

    /** 与工厂同构的自研工具注册面（域依赖 null——只触碰反射注册与权限面）。 */
    private static Toolkit selfBuiltToolkit() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new ResearchTools("permuser", null, null, null, null, null,
                new StrategyLibrary(), Duration.ofSeconds(1)));
        return toolkit;
    }

    @Test
    void everyRegisteredSelfBuiltToolHasAllowRule() {
        Toolkit toolkit = selfBuiltToolkit();
        PermissionContextState context = ResearchAgentFactory.buildPermissionContext(toolkit);
        assertThat(toolkit.getToolNames()).hasSize(7);
        for (String name : toolkit.getToolNames()) {
            assertThat(context.getAllowRules().get(name))
                    .as("工具 %s 缺 ALLOW 规则（将走默认 ASK → 会话空文本终态）", name)
                    .isNotEmpty()
                    .allSatisfy(rule -> assertThat(rule.behavior()).isEqualTo(PermissionBehavior.ALLOW));
        }
    }

    @Test
    void unregisteredToolHasNoAllowRule() {
        Toolkit toolkit = selfBuiltToolkit();
        PermissionContextState context = ResearchAgentFactory.buildPermissionContext(toolkit);
        assertThat(context.getAllowRules()).doesNotContainKey("no_such_tool");
    }

    /**
     * ask-tools 缝（HITL 活体验证入口）：被点名的工具排除出 ALLOW → 回落引擎
     * 缺省 ASK，其余照常放行。这是确认回传链路的可复现激活方式（否则修复后
     * 全放行，ASK 路径无法活体验证）。
     */
    @Test
    void askToolsKeepNamedToolsOutOfAllowList() {
        Toolkit toolkit = selfBuiltToolkit();
        PermissionContextState context = ResearchAgentFactory.buildPermissionContext(
                toolkit, " get_indicators , run_backtest ");
        assertThat(context.getAllowRules()).doesNotContainKey("get_indicators");
        assertThat(context.getAllowRules()).doesNotContainKey("run_backtest");
        assertThat(context.getAllowRules()).containsKey("correlation_analysis");
        assertThat(toolkit.getToolNames()).hasSize(7);
    }

    @Test
    void blankAskToolsIsFullyPermissive() {
        Toolkit toolkit = selfBuiltToolkit();
        for (String blank : new String[] {"", "   ", null, " , ,"}) {
            assertThat(ResearchAgentFactory.buildPermissionContext(toolkit, blank).getAllowRules())
                    .as("ask-tools=%s 应等同缺省全放行", String.valueOf(blank))
                    .hasSize(7);
        }
    }
}
