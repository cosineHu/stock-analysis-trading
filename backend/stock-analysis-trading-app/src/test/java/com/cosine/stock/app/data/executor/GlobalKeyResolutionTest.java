package com.cosine.stock.app.data.executor;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票18 AC4：全局管道 key 解析链 = env 优先 → SYSTEM 凭证池兜底 → null（free-api 通道）。
 * 链上没有用户密钥层。
 */
class GlobalKeyResolutionTest {

    @Test
    void envKeyWinsOverPool() {
        String key = GlobalKeyResolution.envThenPool("env-key", () -> Optional.of("pool-key"));
        assertThat(key).isEqualTo("env-key");
    }

    @Test
    void blankEnvFallsBackToPool() {
        assertThat(GlobalKeyResolution.envThenPool("", () -> Optional.of("pool-key")))
                .isEqualTo("pool-key");
        assertThat(GlobalKeyResolution.envThenPool(null, () -> Optional.of("pool-key")))
                .isEqualTo("pool-key");
        assertThat(GlobalKeyResolution.envThenPool("   ", () -> Optional.of("pool-key")))
                .isEqualTo("pool-key");
    }

    @Test
    void emptyPoolYieldsNullFreeApiSemantics() {
        assertThat(GlobalKeyResolution.envThenPool(null, Optional::empty)).isNull();
        assertThat(GlobalKeyResolution.envThenPool("", Optional::empty)).isNull();
    }

    @Test
    void poolSupplierIsNotConsultedWhenEnvPresent() {
        // env 命中时不解密池条目（ Supplier 惰性 —— 池解密只在必要瞬间发生）
        String key = GlobalKeyResolution.envThenPool("env-key", () -> {
            throw new IllegalStateException("pool must not be touched when env key present");
        });
        assertThat(key).isEqualTo("env-key");
    }
}
