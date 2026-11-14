package com.cosine.stock.app.ai.executor;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 草稿连通性探测（上游 {@code probe_ai_config} 对偶）。
 *
 * <p>本测试只覆盖**不触网**的校验分支：缺参 fail-closed、以及每条失败结果都必须
 * 带 {@code applied=false + note}——那句 note 是「测试通了也不代表配置改好了」的
 * 唯一提示，漏了会让 env 驱动部署的用户误以为能改配置。
 */
final class AiProbeExeTest {

    private static AiProbeExe exe(String envKey, String envUrl, String envModel) {
        return new AiProbeExe(envKey, envUrl, envModel);
    }

    @Test
    void missingApiKeyFailsClosedWithoutNetwork() {
        var result = exe("", "", "").probe(null, "https://api.example.com", "gpt-4o");
        assertThat(result.ok()).isFalse();
        assertThat(result.errorType()).isEqualTo("no_key");
        assertThat(result.error()).contains("API Key");
    }

    @Test
    void missingBaseUrlFailsClosed() {
        var result = exe("", "", "").probe("sk-test", "  ", "gpt-4o");
        assertThat(result.ok()).isFalse();
        assertThat(result.errorType()).isEqualTo("base_url");
    }

    @Test
    void missingModelFailsClosed() {
        var result = exe("", "", "").probe("sk-test", "https://api.example.com", null);
        assertThat(result.ok()).isFalse();
        assertThat(result.errorType()).isEqualTo("model");
    }

    /** 表单值优先，缺则回落 env——上游 {@code req.api_key or secrets_store.get_ai_key()} 同口径。 */
    @Test
    void formValueTakesPrecedenceOverEnv() {
        // 表单给了 key/url 但没给 model → 回落 env 的 model（env 为空才报 model 缺失）
        var withEnvModel = exe("", "", "env-model").probe("sk-form", "https://form.example.com", null);
        assertThat(withEnvModel.ok()).as("env 的 model 兜住了表单缺失").isFalse();
        assertThat(withEnvModel.errorType()).as("应进入网络分支而非 model 校验")
                .isNotEqualTo("model");
    }

    @Test
    void envFallbackCoversAllThree() {
        // 全空表单 + 全空 env → 报 no_key（第一道闸）
        assertThat(exe("", "", "").probe(null, null, null).errorType()).isEqualTo("no_key");
        // 表单全空但 env 有 key → 越过 key 校验，卡在 base_url
        assertThat(exe("sk-env", "", "").probe(null, null, null).errorType()).isEqualTo("base_url");
    }

    /** 每条结果都必须带 note：否则用户会以为测试成功=保存成功。 */
    @Test
    void everyResultCarriesNotSaveableNote() {
        for (var result : List.of(
                exe("", "", "").probe(null, null, null),
                exe("", "", "").probe("sk", "", ""),
                exe("", "", "").probe("sk", "https://x.example.com", ""))) {
            assertThat(result.applied()).as("界面覆写不生效，恒 false").isFalse();
            assertThat(result.note()).as("必须说明测试不等于保存").contains(".env").contains("不会生效");
        }
    }
}
