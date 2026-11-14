package com.cosine.stock.infrastructure.provider.fuyao;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票13 S2：dump 预签名端点契约（endpoints-market-dumps.md）——
 * 请求形状（X-api-key + /api/dump/market-dumps/{type}/download-url）、
 * 响应解析（presigned_url + presigned_url_expires_at ISO8601）、
 * 4040 数据未就绪 → empty（单次、零重试）。
 */
class FuyaoDumpWireMockTest {

    static final Path FIXTURES = Path.of("src/test/resources/fuyao");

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
        return new FuyaoClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(), sleeps::add);
    }

    void stub(String path, String body) {
        upstream.stubFor(get(urlPathEqualTo(path))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(body)));
    }

    @Test
    void presignedRequestShapeAndResponseParsing() throws Exception {
        stub("/api/dump/market-dumps/daily-k/download-url",
                Files.readString(FIXTURES.resolve("dump-presigned-ok.json")));

        Optional<FuyaoClient.PresignedDump> presigned =
                client().presignedDumpUrl("fk-test-123", FuyaoClient.DumpType.DAILY_K);

        assertThat(presigned).isPresent();
        assertThat(presigned.get().url())
                .isEqualTo("http://127.0.0.1:1/s3/daily-k.parquet?sig=placeholder");
        assertThat(presigned.get().expiresAt()).isEqualTo(Instant.parse("2026-09-06T00:05:00Z"));

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/dump/market-dumps/daily-k/download-url"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(sleeps).isEmpty();
    }

    @Test
    void dumpTypeMapsToItsOwnPath() throws Exception {
        stub("/api/dump/market-dumps/daily-k-10d/download-url", """
                {"code":0,"message":"ok","request_id":"r1",
                 "data":{"presigned_url":"%s/s3/ten-day.parquet?sig=x",
                         "presigned_url_expires_at":"2026-09-06T00:05:00Z"}}
                """.formatted(upstream.baseUrl()));

        Optional<FuyaoClient.PresignedDump> presigned =
                client().presignedDumpUrl("k", FuyaoClient.DumpType.DAILY_K_10D);

        assertThat(presigned).isPresent();
        assertThat(presigned.get().url()).contains("/s3/ten-day.parquet");
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/dump/market-dumps/daily-k-10d/download-url"))))
                .hasSize(1);
    }

    @Test
    void notReady4040ReturnsEmptySingleCallNoRetry() throws Exception {
        stub("/api/dump/market-dumps/adjustment-factors/download-url",
                Files.readString(FIXTURES.resolve("dump-not-ready-4040.json")));

        Optional<FuyaoClient.PresignedDump> presigned =
                client().presignedDumpUrl("k", FuyaoClient.DumpType.ADJUSTMENT_FACTORS);

        assertThat(presigned).isEmpty();
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/dump/market-dumps/adjustment-factors/download-url")))).hasSize(1);
        assertThat(sleeps).isEmpty();
    }
}
