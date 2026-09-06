package com.cosine.stock.domain.market;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ThscodeTest {

    @Test
    void bareCodeInfersSuffix() {
        assertThat(Thscode.normalize("600519")).isEqualTo("600519.SH");
        assertThat(Thscode.normalize("000001")).isEqualTo("000001.SZ");
        assertThat(Thscode.normalize("300750")).isEqualTo("300750.SZ");
        assertThat(Thscode.normalize("430047")).isEqualTo("430047.BJ");
        assertThat(Thscode.normalize("830799")).isEqualTo("830799.BJ");
        assertThat(Thscode.normalize("920002")).isEqualTo("920002.BJ");
    }

    @Test
    void suffixedCodeValidatedNotRewritten() {
        assertThat(Thscode.normalize("600519.SH")).isEqualTo("600519.SH");
        assertThat(Thscode.normalize("000001.sz")).isEqualTo("000001.SZ");
        assertThat(Thscode.normalize(" 600519.SH ")).isEqualTo("600519.SH");
    }

    @Test
    void rejectsMalformed() {
        assertThatThrownBy(() -> Thscode.normalize("600519.XX")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Thscode.normalize("500519")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Thscode.normalize("60051A")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Thscode.normalize("60051")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Thscode.normalize("AAPL.US")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Thscode.normalize("")).isInstanceOf(IllegalArgumentException.class);
    }
}
