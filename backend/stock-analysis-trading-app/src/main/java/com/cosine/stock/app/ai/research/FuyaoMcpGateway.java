package com.cosine.stock.app.ai.research;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * fuyao（同花顺 Financial-API）官方托管 MCP ×4 接入（票 M6-03，spec Q1/Q3）：
 * a-share / a-share-index / fund / meta 共 55 工具，streamable HTTP +
 * {@code X-api-key}（与 REST 同 key），零本地进程。
 *
 * <p><b>密钥归属（spec Q3/§9.7）</b>：会话属主 {@code user_secrets(fuyao)} 优先 →
 * SYSTEM 池（{@code FUYAO_API_KEY} env → 池表）回退；回退时会话响应带
 * {@code key_source=system}（前端「系统通道」徽标数据面）。密钥只在构造请求头
 * 的瞬间使用——不落日志、不进响应体、不进 ai_usage_logs（§9.4）。
 *
 * <p><b>每会话注册</b>（Toolkit 每请求构建，INTEGRATION-PLAN §4.3）：单服务失败
 * 只降级该服务不阻断会话（spec Q8「MCP 失败降级」）；全部服务失败/无密钥 →
 * Agent 仅持自研工具继续可用。返回的 wrapper 列表由会话编排方在会话终态
 * {@code close()}（wrapper 持 HTTP 连接，AutoCloseable）。
 */
@Component
public class FuyaoMcpGateway {

    private static final Logger log = LoggerFactory.getLogger(FuyaoMcpGateway.class);

    /** 与 REST 共用的 provider 键名（user_secrets/SYSTEM 池两侧同键）。 */
    public static final String PROVIDER_KEY = "fuyao";
    static final String ENV_KEY = "FUYAO_API_KEY";

    /** key 来源标识（会话响应 key_source 字段；前端「系统通道」徽标数据面）。 */
    public static final String KEY_SOURCE_USER = "user";
    public static final String KEY_SOURCE_SYSTEM = "system";

    /** 官方托管 MCP 四服务（llms-full.txt：/mcp/a-share 等，streamable HTTP）。 */
    public static final List<String> SERVICES =
            List.of("a-share", "a-share-index", "fund", "meta");

    private final UserSecretProvider userSecrets;
    private final SystemDataSourceKeys systemKeys;
    private final UserContextResolver users;
    private final String baseUrl;
    private final Duration connectTimeout;
    /** env 取键 Supplier（单测注入；生产 System.getenv）。 */
    private final Supplier<String> envKey;

    @org.springframework.beans.factory.annotation.Autowired
    public FuyaoMcpGateway(UserSecretProvider userSecrets, SystemDataSourceKeys systemKeys,
                           UserContextResolver users,
                           @Value("${app.ai.research.fuyao-mcp.base-url:https://fuyao.aicubes.cn}") String baseUrl,
                           @Value("${app.ai.research.fuyao-mcp.connect-timeout-seconds:20}") long connectTimeoutSeconds) {
        this(userSecrets, systemKeys, users, baseUrl,
                Duration.ofSeconds(connectTimeoutSeconds), () -> System.getenv(ENV_KEY));
    }

    FuyaoMcpGateway(UserSecretProvider userSecrets, SystemDataSourceKeys systemKeys,
                    UserContextResolver users, String baseUrl, Duration connectTimeout,
                    Supplier<String> envKey) {
        this.userSecrets = userSecrets;
        this.systemKeys = systemKeys;
        this.users = users;
        this.baseUrl = baseUrl;
        this.connectTimeout = connectTimeout;
        this.envKey = envKey;
    }

    /** 解析结果：key 为 null 表示两侧均未配置（来源同为 null）。 */
    public record ResolvedKey(String key, String source) {
    }

    /**
     * 密钥归属解析（spec Q3）：会话属主 user_secrets(fuyao) → SYSTEM 池
     * （FUYAO_API_KEY env → 池表）。
     */
    public ResolvedKey resolveKey(String ownerUsername) {
        Optional<String> userKey = withOwner(ownerUsername, () ->
                userSecrets.plainValue(users.currentUserId(), PROVIDER_KEY));
        if (userKey.isPresent() && !userKey.get().isBlank()) {
            return new ResolvedKey(userKey.get(), KEY_SOURCE_USER);
        }
        String env = envKey.get();
        if (env != null && !env.isBlank()) {
            return new ResolvedKey(env, KEY_SOURCE_SYSTEM);
        }
        Optional<String> pooled = systemKeys.plainValue(PROVIDER_KEY);
        return pooled.filter(k -> !k.isBlank())
                .map(k -> new ResolvedKey(k, KEY_SOURCE_SYSTEM))
                .orElse(new ResolvedKey(null, null));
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
        ResolvedKey resolved = resolveKey(ownerUsername);
        if (resolved.key() == null) {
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

    private <T> T withOwner(String ownerUsername, Supplier<T> body) {
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(new UsernamePasswordAuthenticationToken(ownerUsername, "N/A", List.of()));
        SecurityContextHolder.setContext(ctx);
        try {
            return body.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
