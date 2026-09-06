package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.SnapshotQuote;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fuyao 快照 → SnapshotQuote 归一（票12，契约回放 fixtures/fuyao/snapshot-batch-ok.json）。
 */
class FuyaoSnapshotNormalizerTest {

    @Test
    void normalizesBatchModeItems() throws Exception {
        JsonNode data = new ObjectMapper().readTree(
                getClass().getResourceAsStream("/fuyao/snapshot-batch-ok.json")).path("data");
        List<SnapshotQuote> quotes = new FuyaoSnapshotNormalizer().normalize(data);

        assertThat(quotes).hasSize(1);
        SnapshotQuote q = quotes.get(0);
        assertThat(q.symbol()).isEqualTo("600519.SH");
        assertThat(q.lastPrice()).isEqualTo(1501.2);
        assertThat(q.prevClose()).isEqualTo(1475.5);
        assertThat(q.open()).isEqualTo(1480.0);
        assertThat(q.amount()).isEqualTo(7682100000.0);   // turnover → amount
        // fuyao 直供涨跌幅（price_change_ratio_pct），不推导
        assertThat(q.changePct()).isEqualTo(1.74);
        // 批量模式 timestamp=null（就绪时间语义）→ 不造时间
        assertThat(q.epochMillis()).isNull();
    }
}
