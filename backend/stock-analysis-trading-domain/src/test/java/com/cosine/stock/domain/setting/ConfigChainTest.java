package com.cosine.stock.domain.setting;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 优先级链语义（票09）。
 */
class ConfigChainTest {

    @Test
    void fallsBackThroughLayers() {
        assertThat(ConfigChain.resolve("100", null, null, null)).isEqualTo(Optional.of("100"));
        assertThat(ConfigChain.resolve("100", "200", null, null)).isEqualTo(Optional.of("200"));
        assertThat(ConfigChain.resolve("100", "200", "300", null)).isEqualTo(Optional.of("300"));
        assertThat(ConfigChain.resolve("100", "200", "300", "sk-xxx")).isEqualTo(Optional.of("sk-xxx"));
    }

    @Test
    void blankLayersAreSkipped() {
        assertThat(ConfigChain.resolve("100", "", "  ", null)).isEqualTo(Optional.of("100"));
        assertThat(ConfigChain.resolve(null, null, null, null)).isEmpty();
    }
}
