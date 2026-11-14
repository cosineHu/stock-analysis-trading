package com.cosine.stock.app.ai.executor;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.domain.setting.LlmPurpose;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票16 AC2：purpose 生效链四层级逐级回退（假存储单测，不起 Spring）。
 */
class LlmResolveQryExeTest {

    /** 假配置存储：预置快照按 (userId, purpose) / 默认层归档。 */
    static class FakeConfigStore implements LlmConfigStore {
        final Map<Long, Map<LlmPurpose, Snapshot>> byPurpose = new HashMap<>();
        final Map<Long, Snapshot> byDefault = new HashMap<>();

        Snapshot put(long userId, LlmPurpose purpose, long id, boolean isDefault) {
            Snapshot s = new Snapshot(id, "cfg-" + id, "openai_compatible",
                    "http://fake:" + id + "/v1", "model-" + id, purpose, isDefault);
            if (purpose == LlmPurpose.DEFAULT) {
                byDefault.put(userId, s);
            }
            byPurpose.computeIfAbsent(userId, k -> new HashMap<>()).put(purpose, s);
            return s;
        }

        @Override
        public Optional<Snapshot> findById(long userId, long configId) {
            return byPurpose.getOrDefault(userId, Map.of()).values().stream()
                    .filter(s -> s.id() == configId).findFirst();
        }

        @Override
        public Optional<Snapshot> findEnabledByPurpose(long userId, LlmPurpose purpose) {
            return Optional.ofNullable(byPurpose.getOrDefault(userId, Map.of()).get(purpose));
        }

        @Override
        public Optional<Snapshot> findEnabledDefault(long userId) {
            return Optional.ofNullable(byDefault.get(userId));
        }

        @Override
        public List<Snapshot> listByUser(long userId) {
            return List.of();
        }
    }

    static class FakeSystemSettings implements LlmSystemSettings {
        final Map<String, String> values = new HashMap<>();

        FakeSystemSettings put(String key, String value) {
            values.put(key, value);
            return this;
        }

        @Override
        public Optional<String> stringValue(String configKey) {
            return Optional.ofNullable(values.get(configKey)).filter(v -> !v.isBlank());
        }
    }

    static class FakeSecretProvider implements UserSecretProvider {
        final Map<String, String> plain = new HashMap<>();

        @Override
        public Optional<String> plainValue(long userId, String providerKey) {
            return Optional.ofNullable(plain.get(userId + "|" + providerKey));
        }
    }

    static LlmResolveQryExe exe(LlmConfigStore store, LlmSystemSettings system,
                                FakeSecretProvider secrets, String envBaseUrl, String envModelName, String envKey) {
        return new LlmResolveQryExe(store, system, secrets, envBaseUrl, envModelName, envKey);
    }

    @Test
    void level1PurposeConfigWinsOverDefault() {
        FakeConfigStore store = new FakeConfigStore();
        LlmConfigStore.Snapshot report = store.put(7L, LlmPurpose.REPORT, 101, false);
        store.put(7L, LlmPurpose.DEFAULT, 102, true);
        FakeSecretProvider secrets = new FakeSecretProvider();
        secrets.plain.put("7|llm-config:101", "sk-report-key");

        Optional<LlmResolveQryExe.ResolvedLlm> resolved =
                exe(store, new FakeSystemSettings(), secrets, "", "", "").resolve(7L, LlmPurpose.REPORT);

        assertThat(resolved).isPresent();
        assertThat(resolved.get().source()).isEqualTo("user_purpose");
        assertThat(resolved.get().configId()).isEqualTo(report.id());
        assertThat(resolved.get().baseUrl()).isEqualTo("http://fake:101/v1");
        assertThat(resolved.get().modelName()).isEqualTo("model-101");
        assertThat(resolved.get().apiKey()).isEqualTo("sk-report-key");
    }

    @Test
    void level2FallsBackToUserDefaultWhenPurposeMissing() {
        FakeConfigStore store = new FakeConfigStore();
        store.put(7L, LlmPurpose.DEFAULT, 102, true);
        FakeSecretProvider secrets = new FakeSecretProvider();
        secrets.plain.put("7|llm-config:102", "sk-default-key");

        Optional<LlmResolveQryExe.ResolvedLlm> resolved =
                exe(store, new FakeSystemSettings(), secrets, "", "", "").resolve(7L, LlmPurpose.REPORT);

        assertThat(resolved).isPresent();
        assertThat(resolved.get().source()).isEqualTo("user_default");
        assertThat(resolved.get().configId()).isEqualTo(102L);
        assertThat(resolved.get().apiKey()).isEqualTo("sk-default-key");
    }

    @Test
    void defaultPurposeResolvesDirectlyWithoutSelfFallback() {
        // resolve(DEFAULT) 在 level1 命中即短路，不会二次回落 user_default
        FakeConfigStore store = new FakeConfigStore();
        store.put(7L, LlmPurpose.DEFAULT, 102, true);
        FakeSecretProvider secrets = new FakeSecretProvider();
        secrets.plain.put("7|llm-config:102", "sk-default-key");

        Optional<LlmResolveQryExe.ResolvedLlm> resolved =
                exe(store, new FakeSystemSettings(), secrets, "", "", "").resolve(7L, LlmPurpose.DEFAULT);

        assertThat(resolved).isPresent();
        assertThat(resolved.get().source()).isEqualTo("user_purpose");
        assertThat(resolved.get().configId()).isEqualTo(102L);
    }

    @Test
    void level3FallsBackToSystemModelWithEnvKey() {
        FakeConfigStore store = new FakeConfigStore();
        FakeSystemSettings system = new FakeSystemSettings()
                .put(LlmResolveQryExe.KEY_SYSTEM_BASE_URL, "https://gateway.corp/v1")
                .put(LlmResolveQryExe.KEY_SYSTEM_MODEL_NAME, "shared-model");

        Optional<LlmResolveQryExe.ResolvedLlm> resolved =
                exe(store, system, new FakeSecretProvider(), "http://ignored/v1", "env-model", "sk-env")
                        .resolve(7L, LlmPurpose.RESEARCH_AGENT);

        assertThat(resolved).isPresent();
        assertThat(resolved.get().source()).isEqualTo("system");
        assertThat(resolved.get().configId()).isNull();
        assertThat(resolved.get().providerType()).isEqualTo("openai_compatible");
        assertThat(resolved.get().baseUrl()).isEqualTo("https://gateway.corp/v1");   // 配置中心值优先于 env
        assertThat(resolved.get().modelName()).isEqualTo("shared-model");
        assertThat(resolved.get().apiKey()).isEqualTo("sk-env");                     // 系统级 key = env AI_API_KEY（票04 契约）
    }

    @Test
    void level3SettingsBlankFallsBackToEnvBaseUrlAndModel() {
        Optional<LlmResolveQryExe.ResolvedLlm> resolved =
                exe(new FakeConfigStore(), new FakeSystemSettings(), new FakeSecretProvider(),
                        "http://env-only/v1", "env-model", "sk-env")
                        .resolve(7L, LlmPurpose.REPORT);

        assertThat(resolved).isPresent();
        assertThat(resolved.get().source()).isEqualTo("system");
        assertThat(resolved.get().baseUrl()).isEqualTo("http://env-only/v1");
        assertThat(resolved.get().modelName()).isEqualTo("env-model");
    }

    @Test
    void level4EmptyWhenNothingResolvable() {
        // 无用户配置、SYSTEM 无值、env 未注入 → 落空（调用方抛引导错误 LLM-006）
        Optional<LlmResolveQryExe.ResolvedLlm> resolved =
                exe(new FakeConfigStore(), new FakeSystemSettings(), new FakeSecretProvider(), "", "", "")
                        .resolve(7L, LlmPurpose.REPORT);

        assertThat(resolved).isEmpty();
    }

    @Test
    void level3RequiresBothBaseUrlAndModelName() {
        // 只有 model-name、无 base-url（配置中心与 env 均空）→ fail-closed 落空，不臆造端点
        FakeSystemSettings system = new FakeSystemSettings()
                .put(LlmResolveQryExe.KEY_SYSTEM_MODEL_NAME, "shared-model");
        Optional<LlmResolveQryExe.ResolvedLlm> resolved =
                exe(new FakeConfigStore(), system, new FakeSecretProvider(), "", "", "")
                        .resolve(7L, LlmPurpose.REPORT);

        assertThat(resolved).isEmpty();
    }

    @Test
    void userConfigWithoutKeyYieldsNullApiKey() {
        FakeConfigStore store = new FakeConfigStore();
        store.put(7L, LlmPurpose.REPORT, 101, false);

        Optional<LlmResolveQryExe.ResolvedLlm> resolved =
                exe(store, new FakeSystemSettings(), new FakeSecretProvider(), "", "", "")
                        .resolve(7L, LlmPurpose.REPORT);

        assertThat(resolved).isPresent();
        assertThat(resolved.get().apiKey()).isNull();   // ollama 免密等场景合法
    }
}
