package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.AnomalyReason;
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
import java.util.stream.IntStream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S2（票 M3-07）：FuyaoClient 当日个股异动原因端点
 * （endpoints-special-data.md §4 anomaly-analysis-stock）对 WireMock 复刻契约
 * ——请求形状（X-api-key + thscodes 逗号批量）、响应信封、错误码矩阵
 * （3002 未就绪→empty 零重试、1003 超批量零重试、4001 退避≤3）+ Normalizer
 * 归一（thscode canonical、畸形行跳过、null=未披露保留不补零）。
 * fixture 从 src/test/resources/fuyao/ 读取（契约快照的可执行形态）。
 */
class FuyaoAnomalyWireMockTest {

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
        return new FuyaoClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                sleeps::add);
    }

    String fixture(String name) throws Exception {
        return Files.readString(FIXTURES.resolve(name));
    }

    void stub(String path, String bodyFile) throws Exception {
        upstream.stubFor(get(urlPathEqualTo(path))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(fixture(bodyFile))));
    }

    // ---------------- 请求形状 + 透传 + Normalizer ----------------

    @Test
    void requestShapeAndDataPassthrough() throws Exception {
        stub("/api/a-share/special-data/anomaly-analysis-stock", "anomaly-analysis-stock-ok.json");
        JsonNode data = client().anomalyAnalysisStock("fk-test-123",
                List.of("600519.SH", "000001.SZ")).orElseThrow();

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        // thscodes 逗号批量（无 page/size、无 limit/offset——两分页模型均不适用）
        assertThat(request.getUrl()).contains("thscodes=600519.SH,000001.SZ");
        assertThat(request.getUrl()).doesNotContain("page=").doesNotContain("limit=");

        // data = {timestamp, item[]} 原样透传；null 字段保留不补零
        assertThat(data.path("timestamp").asLong()).isEqualTo(1757150400000L);
        assertThat(data.path("item").get(0).path("analysis_content").asText())
                .contains("主力资金持续流入");
        assertThat(data.path("item").get(1).path("analysis_content").isNull()).isTrue();
        assertThat(data.path("item").get(1).path("keyword_list").isNull()).isTrue();
    }

    @Test
    void normalizerCanonicalizesSkipsMalformedAndPreservesNull() throws Exception {
        stub("/api/a-share/special-data/anomaly-analysis-stock", "anomaly-analysis-stock-ok.json");
        JsonNode data = client().anomalyAnalysisStock("k",
                List.of("600519.SH", "000001.SZ")).orElseThrow();

        List<AnomalyReason> rows = new FuyaoAnomalyNormalizer().normalize(data);
        // 畸形代码行（abc.DEF）+ 缺 thscode 行跳过，不中止整批
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).thscode()).isEqualTo("600519.SH");
        assertThat(rows.get(0).stockName()).isEqualTo("贵州茅台");
        assertThat(rows.get(0).tagName()).isEqualTo("大幅上涨");
        assertThat(rows.get(0).analysisContent()).contains("白酒板块情绪升温");
        assertThat(rows.get(0).keywords()).containsExactly("主力净流入", "板块异动", "大幅上涨");
        // null = 未披露原样保留（不补零、不臆造空串）
        assertThat(rows.get(1).thscode()).isEqualTo("000001.SZ");
        assertThat(rows.get(1).analysisContent()).isNull();
        assertThat(rows.get(1).keywords()).isNull();
    }

    @Test
    void normalizerToleratesNullAndNonObjectData() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(new FuyaoAnomalyNormalizer().normalize(null)).isEmpty();
        assertThat(new FuyaoAnomalyNormalizer().normalize(mapper.valueToTree("x"))).isEmpty();
    }

    // ---------------- 错误码矩阵 ----------------

    @Test
    void notReady3002ReturnsEmptyNoRetry() throws Exception {
        stub("/api/a-share/special-data/anomaly-analysis-stock", "error-3002.json");
        assertThat(client().anomalyAnalysisStock("k", List.of("600519.SH"))).isEmpty();
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))))
                .hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void overBatchLimit1003CallerErrorZeroRetry() throws Exception {
        stub("/api/a-share/special-data/anomaly-analysis-stock", "error-1003.json");
        // 契约：上限按去重前计数（51 个 token 即超）——批量切分由调用方负责
        List<String> codes = IntStream.rangeClosed(0, 50)
                .mapToObj(i -> "60051%d.SH".formatted(i % 10)).toList();
        assertThat(codes).hasSize(51);
        assertThatThrownBy(() -> client().anomalyAnalysisStock("k", codes))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> {
                    FuyaoException fe = (FuyaoException) e;
                    assertThat(fe.upstreamCode()).isEqualTo(1003);
                    assertThat(fe.isCallerError()).isTrue();
                });
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))))
                .hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void rateLimited4001RetriesWithBackoff() throws Exception {
        stub("/api/a-share/special-data/anomaly-analysis-stock", "error-4001.json");
        assertThatThrownBy(() -> client().anomalyAnalysisStock("k", List.of("600519.SH")))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> assertThat(((FuyaoException) e).upstreamCode()).isEqualTo(4001));
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))))
                .hasSize(4);
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000),
                Duration.ofMillis(2000));
    }

    @Test
    void missingParam1001CallerErrorZeroRetry() throws Exception {
        stub("/api/a-share/special-data/anomaly-analysis-stock", "error-1001.json");
        assertThatThrownBy(() -> client().anomalyAnalysisStock("k", List.of()))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> assertThat(((FuyaoException) e).isCallerError()).isTrue());
        assertThat(sleeps).isEmpty();   // 零退避
        // 恰一次上游往返（1001 为服务端响应码，非本地抛出）
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))).hasSize(1);
    }

    // ---------------- Optional 语义 ----------------

}
