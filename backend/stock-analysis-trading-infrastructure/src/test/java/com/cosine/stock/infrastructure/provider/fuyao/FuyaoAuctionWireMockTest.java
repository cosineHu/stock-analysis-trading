package com.cosine.stock.infrastructure.provider.fuyao;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S2（票 M3-02）：FuyaoClient 集合竞价快照（endpoints-auction.md §1）对 WireMock
 * 复刻契约——stage=live/final 两形态、thscodes 逗号批量（1–100）、auction_phase/
 * data_status 透传、item[] 空字段 null 保留（禁止零值/模拟行情补齐）、错误码矩阵。
 */
class FuyaoAuctionWireMockTest {

    static final Path FIXTURES = Path.of("src/test/resources/fuyao");
    static final String PATH = "/api/a-share/auction/snapshot";

    WireMockServer upstream;
    List<Duration> sleeps;

    @BeforeEach
    void start() {
        upstream = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        upstream.start();
        sleeps = new ArrayList<>();
    }

    @AfterEach
    void stop() {
        upstream.stop();
    }

    FuyaoClient client() {
        return new FuyaoClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                sleeps::add);
    }

    String fixture(String name) throws Exception {
        return Files.readString(FIXTURES.resolve(name));
    }

    void stub(String bodyFile) throws Exception {
        upstream.stubFor(get(urlPathEqualTo(PATH))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(fixture(bodyFile))));
    }

    @Test
    void finalStageRequestShapeAndItemPassthrough() throws Exception {
        stub("auction-final-ok.json");
        JsonNode data = client().auctionSnapshot("fk-test-123",
                List.of("600001.SH", "000001.SZ"), FuyaoClient.AuctionStage.FINAL).orElseThrow();

        var request = upstream.findAll(getRequestedFor(urlPathEqualTo(PATH))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(request.getUrl()).contains("thscodes=600001.SH,000001.SZ")
                .contains("stage=final");

        // auction_phase/data_status 原样透传（就绪/停牌状态语义在调用方判定）
        assertThat(data.path("auction_phase").asText()).isEqualTo("final");
        assertThat(data.path("data_status").asText()).isEqualTo("ready");
        // null 保留：auction_volume=null 不补零（契约避错要点）
        assertThat(data.path("item").get(1).path("auction_volume").isNull()).isTrue();
        assertThat(data.path("item").get(1).path("auction_price").asDouble()).isEqualTo(24.2);
    }

    @Test
    void liveStageReachesUpstreamWithStageLive() throws Exception {
        stub("auction-live-ok.json");
        JsonNode data = client().auctionSnapshot("k", List.of("600001.SH"),
                FuyaoClient.AuctionStage.LIVE).orElseThrow();
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(PATH))).get(0).getUrl())
                .contains("stage=live");
        assertThat(data.path("auction_phase").asText()).isEqualTo("live");
    }

    @Test
    void notReady3002ReturnsEmptyNoRetry() throws Exception {
        stub("error-3002.json");
        assertThat(client().auctionSnapshot("k", List.of("600001.SH"),
                FuyaoClient.AuctionStage.FINAL)).isEmpty();
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(PATH)))).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void overBatchLimit1003CallerErrorNoRetry() throws Exception {
        stub("error-1003.json");
        List<String> overLimit = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            overLimit.add(String.format("%06d.SH", 600000 + i));
        }
        assertThatThrownBy(() -> client().auctionSnapshot("k", overLimit,
                FuyaoClient.AuctionStage.FINAL))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> {
                    FuyaoException fe = (FuyaoException) e;
                    assertThat(fe.upstreamCode()).isEqualTo(1003);
                    assertThat(fe.isCallerError()).isTrue();
                });
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(PATH)))).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void rateLimited4001RetriesWithBackoff() throws Exception {
        stub("error-4001.json");
        assertThatThrownBy(() -> client().auctionSnapshot("k", List.of("600001.SH"),
                FuyaoClient.AuctionStage.LIVE))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> assertThat(((FuyaoException) e).upstreamCode()).isEqualTo(4001));
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(PATH)))).hasSize(4);
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000),
                Duration.ofMillis(2000));
    }
}
