package com.cosine.stock.app.ai.research;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FuyaoMcpGateway 单测（票 M6-03）：密钥解析优先级/无密钥空注册/单服务失败降级/
 * 官方托管 MCP 真实注册与 meta 消歧留证（FUYAO_API_KEY 存在时守卫启用）。
 */
class FuyaoMcpGatewayTest {

    /** currentUserId 桩（不触仓储）；SecurityContext 由 gateway withOwner 桥接。 */
    private static UserContextResolver stubUsers() {
        return new UserContextResolver(null) {
            @Override
            public long currentUserId() {
                return 7L;
            }
        };
    }

    private static FuyaoMcpGateway gateway(UserSecretProvider userSecrets,
                                           Optional<String> poolKey, String envKey, String baseUrl) {
        return new FuyaoMcpGateway(userSecrets, provider -> poolKey, stubUsers(),
                baseUrl, Duration.ofSeconds(1), () -> envKey);
    }

    @Test
    void resolveKeyPrefersUserSecretOverSystemPool() {
        FuyaoMcpGateway g = gateway((userId, provider) -> Optional.of("user-key"), Optional.of("pool-key"),
                "env-key", "http://127.0.0.1:1");
        FuyaoMcpGateway.ResolvedKey resolved = g.resolveKey("alice");
        assertThat(resolved.key()).isEqualTo("user-key");
        assertThat(resolved.source()).isEqualTo(FuyaoMcpGateway.KEY_SOURCE_USER);
    }

    @Test
    void resolveKeyFallsBackToEnvThenMarksSystemChannel() {
        FuyaoMcpGateway g = gateway((userId, provider) -> Optional.empty(), Optional.of("pool-key"),
                "env-key", "http://127.0.0.1:1");
        FuyaoMcpGateway.ResolvedKey resolved = g.resolveKey("alice");
        assertThat(resolved.key()).isEqualTo("env-key");
        assertThat(resolved.source()).isEqualTo(FuyaoMcpGateway.KEY_SOURCE_SYSTEM);
    }

    @Test
    void resolveKeyFallsBackToSystemPoolWhenEnvBlank() {
        FuyaoMcpGateway g = gateway((userId, provider) -> Optional.empty(), Optional.of("pool-key"),
                "", "http://127.0.0.1:1");
        FuyaoMcpGateway.ResolvedKey resolved = g.resolveKey("alice");
        assertThat(resolved.key()).isEqualTo("pool-key");
        assertThat(resolved.source()).isEqualTo(FuyaoMcpGateway.KEY_SOURCE_SYSTEM);
    }

    @Test
    void resolveKeyReturnsNullSourceWhenNothingConfigured() {
        FuyaoMcpGateway g = gateway((userId, provider) -> Optional.empty(), Optional.empty(),
                null, "http://127.0.0.1:1");
        FuyaoMcpGateway.ResolvedKey resolved = g.resolveKey("alice");
        assertThat(resolved.key()).isNull();
        assertThat(resolved.source()).isNull();
    }

    @Test
    void registerIntoWithoutKeyLeavesToolkitUntouchedAndReportsUnregistered() {
        Toolkit toolkit = new Toolkit();
        FuyaoMcpGateway g = gateway((userId, provider) -> Optional.empty(), Optional.empty(),
                null, "http://127.0.0.1:1");
        FuyaoMcpGateway.Registration reg = g.registerInto(toolkit, "alice");
        assertThat(reg.registered()).isFalse();
        assertThat(reg.wrappers()).isEmpty();
        assertThat(reg.toolCount()).isZero();
        assertThat(reg.keySource()).isNull();
        assertThat(reg.failedServices()).isEmpty();
        assertThat(toolkit.getToolSchemas()).isEmpty();
    }

    @Test
    void registerIntoDegradesPerServiceWhenEndpointUnreachable() {
        Toolkit toolkit = new Toolkit();
        FuyaoMcpGateway g = gateway((userId, provider) -> Optional.empty(), Optional.empty(),
                "env-key", "http://127.0.0.1:1");
        FuyaoMcpGateway.Registration reg = g.registerInto(toolkit, "alice");
        assertThat(reg.wrappers()).isEmpty();
        assertThat(reg.toolCount()).isZero();
        assertThat(reg.registered()).isFalse();
        assertThat(reg.failedServices()).containsExactlyElementsOf(FuyaoMcpGateway.SERVICES);
        assertThat(reg.keySource()).isEqualTo(FuyaoMcpGateway.KEY_SOURCE_SYSTEM);
        assertThat(toolkit.getToolSchemas()).as("失败服务不挂工具").isEmpty();
    }

    /** 真实托管 MCP 留证（票 M6-03 验收）：注册数 >0 + meta 消歧「贵州茅台」→ 600519。 */
    @Test
    @EnabledIfEnvironmentVariable(named = "FUYAO_API_KEY", matches = ".+")
    void realMcpRegistrationAndMetaDisambiguation() {
        Toolkit toolkit = new Toolkit();
        FuyaoMcpGateway g = gateway((userId, provider) -> Optional.empty(), Optional.empty(),
                System.getenv("FUYAO_API_KEY"), "https://fuyao.aicubes.cn");
        FuyaoMcpGateway.Registration reg = g.registerInto(toolkit, "alice");
        System.out.println("[fuyao-mcp] toolCount=" + reg.toolCount()
                + " failed=" + reg.failedServices());
        assertThat(reg.registered()).as("至少一个服务注册成功").isTrue();
        McpClientWrapper meta = reg.wrappers().stream()
                .filter(w -> w.getName().endsWith("-meta"))
                .findFirst()
                .orElse(null);
        if (meta != null) {
            String text = String.valueOf(meta.callTool("get_meta_tickers_search",
                    java.util.Map.of("q", "贵州茅台")).block(Duration.ofSeconds(30)));
            System.out.println("[fuyao-mcp] meta disambiguation: " + text);
            assertThat(text).as("meta 消歧应命中 600519").contains("600519");
        }
        reg.wrappers().forEach(McpClientWrapper::close);
    }
}
