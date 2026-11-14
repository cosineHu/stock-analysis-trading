package com.cosine.stock.app.ai.research;

import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * vibe-trading MCP 网关单测（checkpoint §二十）：不可达端点降级语义——
 * registered=false、Toolkit 未被污染、wrapper 零遗留。真实 sidecar 注册
 * 需 vibe-trading-mcp 进程在位，走 e2e/部署环境留证（fuyao 真实 MCP
 * 测试同款守卫先例）；工具清单零本地枚举（连上后 listTools 动态发现）。
 */
class VibeMcpGatewayTest {

    @Test
    void unreachableEndpointDegradesWithoutTouchingToolkit() {
        // 不可路由地址：连接快速失败（hermetic，不触外网）
        VibeMcpGateway gateway = new VibeMcpGateway("http://127.0.0.1:1", Duration.ofMillis(200));
        Toolkit toolkit = new Toolkit();
        int registeredBefore = toolkit.getToolNames().size();

        VibeMcpGateway.Registration reg = gateway.registerInto(toolkit);

        assertThat(reg.registered()).as("不可达 → 未挂载").isFalse();
        assertThat(reg.failed()).as("失败标记在位（工厂日志面）").isTrue();
        assertThat(reg.wrappers()).isEmpty();
        assertThat(reg.toolCount()).isZero();
        assertThat(toolkit.getToolNames().size()).as("Toolkit 未被污染")
                .isEqualTo(registeredBefore);
    }

    @Test
    void emptyRegistrationIsUnregisteredWithoutFailureFlag() {
        VibeMcpGateway.Registration reg = VibeMcpGateway.empty();
        assertThat(reg.registered()).isFalse();
        assertThat(reg.failed()).isFalse();
        assertThat(reg.wrappers()).isEmpty();
    }
}
