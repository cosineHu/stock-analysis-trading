package com.cosine.stock.app.ai.research;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;

import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * fuyao（同花顺 Financial-API）官方托管 MCP ×4 接入（票 M6-03，spec Q1/Q3）：
 * a-share / a-share-index / fund / meta 共 55 工具，streamable HTTP +
 * {@code X-api-key}（与 REST 同 key），零本地进程。
 *
 * <p><b>密钥归属（spec Q3/§9.7）</b>：经 {@link FuyaoKeyResolver} 统一解析（会话
 * 属主 user_secrets(fuyao) 优先 → SYSTEM 池回退；架构巡检 C1 前本类自持解析链而
 * M8 三域 env-only 不一致，已归一）。回退时会话响应带 {@code key_source=system}
 * （前端「系统通道」徽标数据面）。密钥只在构造请求头的瞬间使用——不落日志、
 * 不进响应体、不进 ai_usage_logs（§9.4）。
 *
 * <p><b>每会话注册</b>（Toolkit 每请求构建，INTEGRATION-PLAN §4.3）：单服务失败
 * 只降级该服务不阻断会话（spec Q8「MCP 失败降级」）；全部服务失败/无密钥 →
 * Agent 仅持自研工具继续可用。返回的 wrapper 列表由会话编排方在会话终态
 * {@code close()}（wrapper 持 HTTP 连接，AutoCloseable）。
 */
@Component
public class FuyaoMcpGateway {

    private static final Logger log = LoggerFactory.getLogger(FuyaoMcpGateway.class);

    /** 官方托管 MCP 四服务（llms-full.txt：/mcp/a-share 等，streamable HTTP）。 */
    public static final List<String> SERVICES =
            List.of("a-share", "a-share-index", "fund", "meta");

    private final FuyaoKeyResolver resolver;
    private final String baseUrl;
    private final Duration connectTimeout;

    @Autowired
    public FuyaoMcpGateway(FuyaoKeyResolver resolver,
                           @Value("${app.ai.research.fuyao-mcp.base-url:https://fuyao.aicubes.cn}") String baseUrl,
                           @Value("${app.ai.research.fuyao-mcp.connect-timeout-seconds:20}") long connectTimeoutSeconds) {
        this(resolver, baseUrl, Duration.ofSeconds(connectTimeoutSeconds));
    }

    FuyaoMcpGateway(FuyaoKeyResolver resolver, String baseUrl, Duration connectTimeout) {
        this.resolver = resolver;
        this.baseUrl = baseUrl;
        this.connectTimeout = connectTimeout;
    }

    /**
     * 会话级注册产物：wrapper 列表（会话终态 close）/成功服务数/失败服务清单/
     * key 来源。{@code registered=false} 表示未挂任何 MCP 工具（无密钥或全失败）。
     */
    public record Registration(List<McpClientWrapper> wrappers, String keySource,
                               int toolCount, List<String> failedServices) {
        public boolean registered() {
            return toolCount > 0;
        }
    }

    /**
     * 向会话 Toolkit 注册 fuyao ×4：逐服务 buildSync（连接+初始化）→
     * registerMcpClient → listTools 计数。单服务失败记入 failedServices 继续其余
     * （spec Q8 降级语义）；无密钥 → 空 Registration（Agent 仅自研工具）。
     */
    public Registration registerInto(Toolkit toolkit, String ownerUsername) {
        FuyaoKeyResolver.ResolvedKey resolved = resolver.resolveForOwner(ownerUsername);
        if (!resolved.available()) {
            log.info("fuyao MCP: no key for {} (user_secrets & system pool), agent runs self-built tools only",
                    ownerUsername);
            return new Registration(List.of(), null, 0, List.of());
        }
        List<McpClientWrapper> wrappers = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        int toolCount = 0;
        for (String service : SERVICES) {
            McpClientWrapper wrapper = null;
            try {
                wrapper = McpClientBuilder.create("fuyao-" + service)
                        .streamableHttpTransport(baseUrl + "/mcp/" + service)
                        .header("X-api-key", resolved.key())
                        .timeout(connectTimeout)
                        .initializationTimeout(connectTimeout)
                        .buildSync();
                toolkit.registerMcpClient(wrapper).block(Duration.ofSeconds(30));
                int count = wrapper.listTools().block(Duration.ofSeconds(30)).size();
                wrappers.add(wrapper);
                toolCount += count;
                log.info("fuyao MCP service {} registered with {} tools (key_source={})",
                        service, count, resolved.source());
            } catch (RuntimeException e) {
                if (wrapper != null) {
                    try {
                        wrapper.close();   // 半初始化连接不遗留
                    } catch (RuntimeException closeError) {
                        log.debug("fuyao MCP failed wrapper close ignored: {}", closeError.toString());
                    }
                }
                failed.add(service);
                log.warn("fuyao MCP service {} failed, degrading: {}", service, e.toString());
            }
        }
        return new Registration(List.copyOf(wrappers), resolved.source(), toolCount, List.copyOf(failed));
    }
}
