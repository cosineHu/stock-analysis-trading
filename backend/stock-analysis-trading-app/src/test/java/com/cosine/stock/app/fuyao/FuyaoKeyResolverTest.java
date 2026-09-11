package com.cosine.stock.app.fuyao;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FuyaoKeyResolver 单测（架构巡检 C1）：解析链优先级 user_secrets → env → SYSTEM
 * 池（ADR-0005 用户密钥优先）、无 key 三层皆空、owner 桥接面同链（虚拟线程无
 * SecurityContext——withOwner 后 currentUserId 走桩）。
 */
class FuyaoKeyResolverTest {

    /** currentUserId 桩（不触仓储）；resolveForOwner 经 withOwner 桥接后可达。 */
    private static UserContextResolver stubUsers() {
        return new UserContextResolver(null) {
            @Override
            public long currentUserId() {
                return 7L;
            }
        };
    }

    private static FuyaoKeyResolver resolver(UserSecretProvider userSecrets,
                                             Optional<String> poolKey, String envKey) {
        return new FuyaoKeyResolver(userSecrets, provider -> poolKey, stubUsers(), () -> envKey);
    }

    @Test
    void resolveForOwnerPrefersUserSecretOverSystemPool() {
        FuyaoKeyResolver r = resolver((userId, provider) -> Optional.of("user-key"),
                Optional.of("pool-key"), "env-key");
        FuyaoKeyResolver.ResolvedKey resolved = r.resolveForOwner("alice");
        assertThat(resolved.key()).isEqualTo("user-key");
        assertThat(resolved.source()).isEqualTo(FuyaoKeyResolver.SOURCE_USER);
        assertThat(resolved.available()).isTrue();
    }

    @Test
    void resolveForOwnerFallsBackToEnvThenMarksSystemChannel() {
        FuyaoKeyResolver r = resolver((userId, provider) -> Optional.empty(),
                Optional.of("pool-key"), "env-key");
        FuyaoKeyResolver.ResolvedKey resolved = r.resolveForOwner("alice");
        assertThat(resolved.key()).isEqualTo("env-key");
        assertThat(resolved.source()).isEqualTo(FuyaoKeyResolver.SOURCE_SYSTEM);
    }

    @Test
    void resolveForOwnerFallsBackToSystemPoolWhenEnvBlank() {
        FuyaoKeyResolver r = resolver((userId, provider) -> Optional.empty(),
                Optional.of("pool-key"), "");
        FuyaoKeyResolver.ResolvedKey resolved = r.resolveForOwner("alice");
        assertThat(resolved.key()).isEqualTo("pool-key");
        assertThat(resolved.source()).isEqualTo(FuyaoKeyResolver.SOURCE_SYSTEM);
    }

    @Test
    void resolveReturnsNullSourceWhenNothingConfigured() {
        FuyaoKeyResolver r = resolver((userId, provider) -> Optional.empty(),
                Optional.empty(), null);
        FuyaoKeyResolver.ResolvedKey resolved = r.resolveForOwner("alice");
        assertThat(resolved.key()).isNull();
        assertThat(resolved.source()).isNull();
        assertThat(resolved.available()).isFalse();
        assertThat(resolved.optional()).isEmpty();
    }

    @Test
    void userSecretBlankValueFallsThroughToNextLayer() {
        // user_secrets 命中但值为空白 = 未配置语义，继续 env 层（与原网关链一致）
        FuyaoKeyResolver r = resolver((userId, provider) -> Optional.of("  "),
                Optional.empty(), "env-key");
        FuyaoKeyResolver.ResolvedKey resolved = r.resolveForOwner("alice");
        assertThat(resolved.key()).isEqualTo("env-key");
        assertThat(resolved.source()).isEqualTo(FuyaoKeyResolver.SOURCE_SYSTEM);
    }

    @Test
    void fixedStubReturnsConstantRegardlessOfOwner() {
        FuyaoKeyResolver stub = FuyaoKeyResolver.fixed("k", FuyaoKeyResolver.SOURCE_USER);
        assertThat(stub.resolveForOwner("alice").key()).isEqualTo("k");
        assertThat(stub.resolveForCurrentUser().source()).isEqualTo(FuyaoKeyResolver.SOURCE_USER);
        assertThat(FuyaoKeyResolver.fixed(null, null).resolveForCurrentUser().available()).isFalse();
    }
}
