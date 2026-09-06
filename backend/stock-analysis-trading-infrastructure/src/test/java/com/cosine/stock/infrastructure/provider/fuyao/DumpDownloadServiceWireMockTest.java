package com.cosine.stock.infrastructure.provider.fuyao;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票13 S2：预签名 URL 即取即用 + 过期（403）自动重签。
 * 「~5 分钟时效」以契约规定的过期指示（HTTP 403）模拟：
 * 首签 URL 已过期 → 403 → 重签 → 新 URL 下载成功。
 */
class DumpDownloadServiceWireMockTest {

    static final String SIGN_PATH = "/api/dump/market-dumps/daily-k/download-url";

    WireMockServer upstream;
    List<Duration> sleeps;

    @TempDir
    Path workDir;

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

    DumpDownloadService service() {
        FuyaoClient client = new FuyaoClient(
                WebClient.builder().baseUrl(upstream.baseUrl()).build(), sleeps::add);
        return new DumpDownloadService(client,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    void stubSign(String presignedPath) {
        upstream.stubFor(get(urlPathEqualTo(SIGN_PATH))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r1",
                                 "data":{"presigned_url":"%s%s",
                                         "presigned_url_expires_at":"2026-09-06T00:05:00Z"}}
                                """.formatted(upstream.baseUrl(), presignedPath))));
    }

    @Test
    void downloadsFileFromFreshPresignedUrl() throws Exception {
        stubSign("/s3/fresh.parquet");
        byte[] payload = "PARQUET-BYTES-1".getBytes();
        upstream.stubFor(get(urlPathEqualTo("/s3/fresh.parquet"))
                .willReturn(aResponse().withBody(payload)));

        Path target = workDir.resolve("dumps/daily-k.parquet");
        Path downloaded = service().download("k", FuyaoClient.DumpType.DAILY_K, target);

        assertThat(downloaded).isEqualTo(target);
        assertThat(Files.readAllBytes(target)).isEqualTo(payload);
        // 即取即用：签名 1 次 + 下载 1 次
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(SIGN_PATH)))).hasSize(1);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/s3/fresh.parquet")))).hasSize(1);
    }

    @Test
    void expiredUrl403TriggersReSignAndRetrySucceeds() throws Exception {
        // 场景：第一次签名返回过期 URL（/s3/expired.parquet），重签返回新 URL（/s3/fresh2.parquet）
        upstream.stubFor(get(urlPathEqualTo(SIGN_PATH))
                .inScenario("expired").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r1",
                                 "data":{"presigned_url":"%s/s3/expired.parquet?sig=old",
                                         "presigned_url_expires_at":"2026-09-06T00:00:01Z"}}
                                """.formatted(upstream.baseUrl())))
                .willSetStateTo("resigned"));
        upstream.stubFor(get(urlPathEqualTo(SIGN_PATH))
                .inScenario("expired").whenScenarioStateIs("resigned")
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r2",
                                 "data":{"presigned_url":"%s/s3/fresh2.parquet?sig=new",
                                         "presigned_url_expires_at":"2026-09-06T00:05:00Z"}}
                                """.formatted(upstream.baseUrl()))));
        upstream.stubFor(get(urlPathEqualTo("/s3/expired.parquet"))
                .willReturn(aResponse().withStatus(403).withBody("Request has expired")));
        byte[] payload = "PARQUET-BYTES-2".getBytes();
        upstream.stubFor(get(urlPathEqualTo("/s3/fresh2.parquet"))
                .willReturn(aResponse().withBody(payload)));

        Path target = workDir.resolve("daily-k.parquet");
        Path downloaded = service().download("k", FuyaoClient.DumpType.DAILY_K, target);

        assertThat(Files.readAllBytes(downloaded)).isEqualTo(payload);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(SIGN_PATH)))).hasSize(2);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/s3/expired.parquet")))).hasSize(1);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/s3/fresh2.parquet")))).hasSize(1);
    }

    @Test
    void persistent403AfterReSignFailsWithClearError() {
        stubSign("/s3/still-expired.parquet");
        upstream.stubFor(get(urlPathEqualTo("/s3/still-expired.parquet"))
                .willReturn(aResponse().withStatus(403).withBody("Request has expired")));

        Path target = workDir.resolve("daily-k.parquet");
        assertThatThrownBy(() -> service().download("k", FuyaoClient.DumpType.DAILY_K, target))
                .isInstanceOf(FuyaoException.class)
                .hasMessageContaining("re-sign");
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(SIGN_PATH)))).hasSize(2);
    }

    @Test
    void http500OnDownloadFailsFastWithoutReSign() {
        stubSign("/s3/broken.parquet");
        upstream.stubFor(get(urlPathEqualTo("/s3/broken.parquet"))
                .willReturn(aResponse().withStatus(500)));

        Path target = workDir.resolve("daily-k.parquet");
        assertThatThrownBy(() -> service().download("k", FuyaoClient.DumpType.DAILY_K, target))
                .isInstanceOf(FuyaoException.class)
                .hasMessageContaining("500");
        // 500 不是过期指示：不重签
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo(SIGN_PATH)))).hasSize(1);
    }
}
