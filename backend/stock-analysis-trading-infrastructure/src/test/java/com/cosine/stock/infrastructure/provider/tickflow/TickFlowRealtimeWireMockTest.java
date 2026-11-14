package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S2（票12）：实时链路客户端契约——POST /v1/quotes（SDK quotes.get_by_symbols）与
 * /v1/klines/batch period=1m（SDK klines.batch 分钟形态），及其归一化。
 */
class TickFlowRealtimeWireMockTest {

    static final ObjectMapper JSON = new ObjectMapper();

    /** 2026-01-05 09:31/09:32 北京墙钟对应的 UTC 毫秒（SDK Quote timestamp 语义）。 */
    static final String QUOTES_DATA = """
            [
              {"symbol": "600519.SH", "name": "贵州茅台", "last_price": 1501.2, "prev_close": 1475.5,
               "open": 1480.0, "high": 1510.5, "low": 1477.1, "volume": 51383.0,
               "amount": 7682100000.0, "timestamp": 1767576660000},
              {"symbol": "000001.SZ", "last_price": 10.4, "prev_close": null,
               "open": 10.1, "high": 10.5, "low": 10.0, "volume": null, "amount": null}
            ]""";

    static final String MINUTE_DATA = """
            {"600519.SH": {"timestamp": [1767576660000, 1767576720000],
              "open": [null, 1488.0], "high": [1487.0, 1490.0], "low": [1485.0, 1487.0],
              "close": [1486.0, 1489.0], "volume": [1200.0, 980.0], "amount": [1789.0, null]}}""";

    WireMockServer upstream;

    @BeforeEach
    void start() {
        upstream = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        upstream.start();
    }

    @AfterEach
    void stop() {
        upstream.stop();
    }

    TickFlowClient client(String tier) {
        return new TickFlowClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                TickFlowTiers.loadDefault(), tier, Clock.fixed(Instant.now(), ZoneId.of("UTC")));
    }

    @Test
    void quotesBatchPostsSymbolsBodyWithApiKey() throws Exception {
        upstream.stubFor(post(urlPathEqualTo("/v1/quotes"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":" + QUOTES_DATA + "}")));
        JsonNode data = client("pro").quotesBatch("sk-rt-123", List.of("600519.SH"));

        var request = upstream.findAll(postRequestedFor(urlPathEqualTo("/v1/quotes"))).get(0);
        assertThat(request.getHeader("x-api-key")).isEqualTo("sk-rt-123");
        assertThat(request.getBodyAsString()).isEqualTo("{\"symbols\":[\"600519.SH\"]}");

        List<SnapshotQuote> quotes = new TickFlowQuoteNormalizer().normalize(data);
        assertThat(quotes).hasSize(2);
        SnapshotQuote q = quotes.stream()
                .filter(s -> s.symbol().equals("600519.SH")).findFirst().orElseThrow();
        assertThat(q.name()).isEqualTo("贵州茅台");
        assertThat(q.lastPrice()).isEqualTo(1501.2);
        // TickFlow 无 change_pct → (last-prev)/prev 推导；prev 缺失 → null 不造数
        assertThat(q.changePct()).isCloseTo(1.7418, Offset.offset(1e-4));
        SnapshotQuote bare = quotes.stream()
                .filter(s -> s.symbol().equals("000001.SZ")).findFirst().orElseThrow();
        assertThat(bare.changePct()).isNull();
        assertThat(bare.volume()).isNull();
    }

    @Test
    void quotesBatchFailsClosedWhenTierLacksCapability() {
        // none 档无实时行情（tiers.yaml）：fail-closed，不静默降级
        assertThatThrownBy(() -> client("none").quotesBatch(null, List.of("600519.SH")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("quote.batch");
    }

    @Test
    void minuteBatchUsesPeriod1mAndNormalizesToBeijingMinutes() throws Exception {
        upstream.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":" + MINUTE_DATA + "}")));
        JsonNode data = client("pro").minuteBatch("sk-rt-123", List.of("600519.SH"), 240,
                1767542400000L, 1767628799999L);

        var request = upstream.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch"))).get(0);
        assertThat(request.getHeader("x-api-key")).isEqualTo("sk-rt-123");
        assertThat(request.getUrl()).contains("period=1m").contains("count=240")
                .contains("start_time=1767542400000").contains("end_time=1767628799999");

        List<MinuteKlineRow> rows = new TickFlowMinuteNormalizer().normalize(data);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).datetime()).isEqualTo("2026-01-05T09:31");
        assertThat(rows.get(1).datetime()).isEqualTo("2026-01-05T09:32");
        // open/volume/amount null 语义：未披露不补零
        assertThat(rows.get(0).open()).isNull();
        assertThat(rows.get(1).open()).isEqualTo(1488.0);
        assertThat(rows.get(1).amount()).isNull();
        assertThat(rows.get(0).close()).isEqualTo(1486.0);
    }

    @Test
    void quoteBatchChunkingFollowsTierBatchSize() {
        upstream.stubFor(post(urlPathEqualTo("/v1/quotes"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":[]}")));
        RateLimitTierTable tiers = TickFlowTiers.single("pro", TickFlowClient.CAP_QUOTE_BATCH, 60, 2);
        TickFlowClient c = new TickFlowClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                tiers, "pro", Clock.fixed(Instant.now(), ZoneId.of("UTC")));
        c.quotesBatch(null, List.of("A.SH", "B.SH", "C.SH"));
        assertThat(upstream.findAll(postRequestedFor(urlPathEqualTo("/v1/quotes")))).hasSize(2);
    }

    @Test
    void quotesRequestBodyIsBareSymbolsArray() {
        upstream.stubFor(post(urlPathEqualTo("/v1/quotes"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":[]}")));
        client("pro").quotesBatch("k", List.of("600519.SH", "000001.SZ"));
        upstream.verify(postRequestedFor(urlPathEqualTo("/v1/quotes"))
                .withRequestBody(equalToJson("{\"symbols\":[\"600519.SH\",\"000001.SZ\"]}")));
    }
}
