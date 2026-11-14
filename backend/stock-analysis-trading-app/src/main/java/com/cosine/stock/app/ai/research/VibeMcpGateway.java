package com.cosine.stock.app.ai.research;

import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;

import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * vibe-trading MCP sidecar 接入（M6 验收线补全，checkpoint §二十）：上游
 * vibe-trading-mcp（HKUDS/Vibe-Trading，upstream-lock pinned 5c2766f9eca2，
 * integration 记 {@code mcp://vibe-trading-mcp} + {@code rest+sse://127.0.0.1:8899}）
 * ——研究 Agent 的第二个 MCP 工具源，补齐「fuyao/VT 工具经 MCP 可调」验收半边。
 *
 * <p><b>与 fuyao 网关的两点差异</b>：① 本地 sidecar 无鉴权（无 X-api-key、无密钥
 * 解析链）；② SSE 传输（{@link McpClientBuilder#sseTransport}）对应 lock 的
 * rest+sse 集成口径。工具清单<b>不做本地枚举</b>（零编造纪律）：连上后经 MCP
 * listTools 动态发现，schema 以服务端为准；端点不可达（sidecar 未启动/重启中）
 * → 降级为空注册，Agent 仅持自研 + fuyao 工具继续可用（spec Q8 降级语义，
 * fuyao 网关同款）。挂载的工具照常进 permissionContext ALLOW 名单（工厂统一）。
 */
@Component
public class VibeMcpGateway {

    private static final Logger log = LoggerFactory.getLogger(VibeMcpGateway.class);

    private final String url;
    private final Duration connectTimeout;

    @Autowired
    public VibeMcpGateway(
            @Value("${app.ai.research.vibe-mcp.url:http://127.0.0.1:8899}") String url,
            @Value("${app.ai.research.vibe-mcp.connect-timeout-seconds:5}") long connectTimeoutSeconds) {
        this(url, Duration.ofSeconds(connectTimeoutSeconds));
    }

    VibeMcpGateway(String url, Duration connectTimeout) {
        this.url = url;
        this.connectTimeout = connectTimeout;
    }

    /**
     * 会话级注册产物：wrapper 列表（会话终态 close）/工具数/失败标记。
     * {@code registered=false} 表示未挂上（端点不可达）——Agent 照常构建。
     */
    public record Registration(List<McpClientWrapper> wrappers, int toolCount, boolean failed) {
        public boolean registered() {
            return toolCount > 0;
        }
    }

    /** 向会话 Toolkit 注册 vibe-trading MCP：SSE 连接 → listTools 动态发现；失败降级。 */
    public Registration registerInto(Toolkit toolkit) {
        McpClientWrapper wrapper = null;
        try {
            wrapper = McpClientBuilder.create("vibe-trading")
                    .sseTransport(url)
                    .timeout(connectTimeout)
                    .initializationTimeout(connectTimeout)
                    .buildSync();
            toolkit.registerMcpClient(wrapper).block(Duration.ofSeconds(30));
            int count = wrapper.listTools().block(Duration.ofSeconds(30)).size();
            log.info("vibe-trading MCP registered with {} tools from {}", count, url);
            return new Registration(List.of(wrapper), count, false);
        } catch (RuntimeException e) {
            if (wrapper != null) {
                try {
                    wrapper.close();   // 半初始化连接不遗留
                } catch (RuntimeException closeError) {
                    log.debug("vibe MCP failed wrapper close ignored: {}", closeError.toString());
                }
            }
            log.warn("vibe-trading MCP at {} unreachable, degrading: {}", url, e.toString());
            return new Registration(List.of(), 0, true);
        }
    }

    /** 空注册（测试/禁用面用）。 */
    public static Registration empty() {
        return new Registration(List.of(), 0, false);
    }
}
