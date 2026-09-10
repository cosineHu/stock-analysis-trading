package com.cosine.stock.app.mining;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构评审候选 7：Python 子进程安全白名单单点断言——两消费面
 * （MiningSidecarLauncher sidecar / MiningCandidatePromotionExe py_compile）
 * 共用 {@link PythonProcessPolicy#ENV_WHITELIST}，键集必须覆盖执行所需且
 * 不含密钥类/本仓专有变量。
 */
class PythonProcessPolicyTest {

    @Test
    void whitelistCoversExecutionEssentials() {
        var keys = new HashSet<>(Arrays.asList(PythonProcessPolicy.ENV_WHITELIST));
        assertThat(keys).contains("PATH", "PYTHONUNBUFFERED", "LC_CTYPE",
                "PROCESSOR_ARCHITECTURE", "SYSTEMROOT");
    }

    @Test
    void whitelistExcludesSecretishAndAppKeys() {
        var keys = new HashSet<>(Arrays.asList(PythonProcessPolicy.ENV_WHITELIST));
        assertThat(keys).noneMatch(k -> k.contains("KEY") || k.contains("SECRET")
                || k.contains("TOKEN") || k.startsWith("AI_") || k.startsWith("APP_"));
    }

    @Test
    void whitelistedEnvironmentOnlyContainsWhitelistKeysAndForcesUnbuffered() {
        Map<String, String> env = PythonProcessPolicy.whitelistedEnvironment();
        assertThat(env).containsEntry("PYTHONUNBUFFERED", "1");
        assertThat(env.keySet()).allMatch(keys -> Arrays.asList(PythonProcessPolicy.ENV_WHITELIST).contains(keys));
    }
}
