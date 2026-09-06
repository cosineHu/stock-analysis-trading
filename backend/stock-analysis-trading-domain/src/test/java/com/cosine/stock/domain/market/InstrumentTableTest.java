package com.cosine.stock.domain.market;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class InstrumentTableTest {

    @Test
    void resolvesBothDirectionsAndInfersUnknownAliases() {
        InstrumentTable table = InstrumentTable.of(List.of("600519", "000001.SZ"));

        assertThat(table.resolveToThscode("600519")).contains("600519.SH");
        assertThat(table.resolveToThscode("600519.SH")).contains("600519.SH");
        // 未注册但规则可推断 → 仍可解析
        assertThat(table.resolveToThscode("300750")).contains("300750.SZ");
        // 不可推断
        assertThat(table.resolveToThscode("AAPL.US")).isEmpty();
        assertThat(table.resolveToThscode(null)).isEmpty();

        assertThat(table.thscodeToSymbol("600519.SH")).contains("600519.SH");
        assertThat(table.thscodes()).containsExactlyInAnyOrder("600519.SH", "000001.SZ");
    }
}
