package com.cosine.stock.app.fuyao;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * fuyao 密钥归属解析（架构巡检 C1 归一，2026-09-11）：唯一解析链——
 * 当前用户 {@code user_secrets(fuyao)} → {@code FUYAO_API_KEY} env → SYSTEM 池表
 * （ADR-0005「用户密钥优先」）。此前研究 Agent（FuyaoMcpGateway）走全链，而事件
 * 风向标/财报分析/热力图（M8 三 exe）各自手写 env-only + Supplier 测试桥——用户
 * 配置的 fuyao key 在 M8 两域不生效且不可感知；本类收敛为一处，用户触发的按需
 * 取数统一经此解析。
 *
 * <p>边界（SystemDataSourceKeys 类注释口径）：全局管道路径（轮询/盘后）不经本类，
 * 仍直取 SYSTEM 池——用户凭证仅用于用户触发的按需取数，两侧严格分属。
 *
 * <p>面二：{@link #resolveForCurrentUser()}（Controller 请求线程，SecurityContext
 * 在位）与 {@link #resolveForOwner(String)}（Agent 工具虚拟线程，无
 * SecurityContext——以会话属主 username 桥接后同链解析，桥接逻辑单点在本类）。
 * key 只在构造请求头瞬间使用——不落日志、不进响应体（§9.4）。
 */
@Component
public class FuyaoKeyResolver {

    /** 与 REST/MCP 共用的 provider 键名（user_secrets/SYSTEM 池两侧同键）。 */
    public static final String PROVIDER_KEY = "fuyao";
    static final String ENV_KEY = "FUYAO_API_KEY";

    /** key 来源标识（key_source 字段；前端「系统通道」徽标数据面）。 */
    public static final String SOURCE_USER = "user";
    public static final String SOURCE_SYSTEM = "system";

    /** 解析结果：key 为 null 表示三层均未配置（source 同为 null）。 */
    public record ResolvedKey(String key, String source) {

        public boolean available() {
            return key != null && !key.isBlank();
        }

        public Optional<String> optional() {
            return Optional.ofNullable(key).filter(k -> !k.isBlank());
        }
    }

    private final UserSecretProvider userSecrets;
    private final SystemDataSourceKeys systemKeys;
    private final UserContextResolver users;
    private final Supplier<String> envKey;

    @Autowired
    public FuyaoKeyResolver(UserSecretProvider userSecrets, SystemDataSourceKeys systemKeys,
                            UserContextResolver users,
                            @Value("${FUYAO_API_KEY:}") String envKey) {
        // env 键经 Spring 属性源（环境变量天然并入；FlowTest 的 DynamicPropertyRegistry
        // 亦走此路——System.getenv 直读会漏测试属性注入）
        this(userSecrets, systemKeys, users, () -> envKey);
    }

    /** 测试/特殊装配面：显式 env 供应商（跨包测试需 public；Spring 走 3 参生产构造）。 */
    public FuyaoKeyResolver(UserSecretProvider userSecrets, SystemDataSourceKeys systemKeys,
                            UserContextResolver users, Supplier<String> envKey) {
        this.userSecrets = userSecrets;
        this.systemKeys = systemKeys;
        this.users = users;
        this.envKey = envKey;
    }

    /**
     * 请求线程面：当前登录用户优先（Controller 入口语义）。用户体系 v2 起匿名
     * 感知——游客（公共只读面）无用户凭证层，直接走 env → SYSTEM 池降级链
     * （{@link #resolveForPublic()}），不再抛「no authenticated user」。
     */
    public ResolvedKey resolveForCurrentUser() {
        Long userId = users.currentUserIdOrNull();
        return userId == null ? resolveForPublic() : resolve(userId);
    }

    /**
     * 公共只读面降级链：env → SYSTEM 池（跳过 user_secrets——游客本就无用户层）。
     * 与 {@link #resolve(long)} 的系统段逐字同语义。
     */
    public ResolvedKey resolveForPublic() {
        String env = envKey.get();
        if (env != null && !env.isBlank()) {
            return new ResolvedKey(env, SOURCE_SYSTEM);
        }
        return systemKeys.plainValue(PROVIDER_KEY)
                .filter(k -> !k.isBlank())
                .map(k -> new ResolvedKey(k, SOURCE_SYSTEM))
                .orElse(new ResolvedKey(null, null));
    }

    /** Agent 工具/虚拟线程面：以会话属主 username 桥接 SecurityContext 后同链解析。 */
    public ResolvedKey resolveForOwner(String ownerUsername) {
        return withOwner(ownerUsername, () -> resolve(users.currentUserId()));
    }

    /** 解析链：user_secrets → env → SYSTEM 池（与原 FuyaoMcpGateway 链逐字同语义）。 */
    private ResolvedKey resolve(long userId) {
        Optional<String> userKey = userSecrets.plainValue(userId, PROVIDER_KEY);
        if (userKey.isPresent() && !userKey.get().isBlank()) {
            return new ResolvedKey(userKey.get(), SOURCE_USER);
        }
        String env = envKey.get();
        if (env != null && !env.isBlank()) {
            return new ResolvedKey(env, SOURCE_SYSTEM);
        }
        return systemKeys.plainValue(PROVIDER_KEY)
                .filter(k -> !k.isBlank())
                .map(k -> new ResolvedKey(k, SOURCE_SYSTEM))
                .orElse(new ResolvedKey(null, null));
    }

    /** 工具线程桥接（原 ResearchTools/FuyaoMcpGateway 双份收敛至此单点）。 */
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

    /** 测试桩：固定解析结果（不触仓储/环境；fixed(null,null)=未配置面）。 */
    public static FuyaoKeyResolver fixed(String key, String source) {
        return new FuyaoKeyResolver(null, null, null, () -> null) {
            @Override
            public ResolvedKey resolveForCurrentUser() {
                return new ResolvedKey(key, source);
            }

            @Override
            public ResolvedKey resolveForOwner(String ownerUsername) {
                return new ResolvedKey(key, source);
            }
        };
    }
}
