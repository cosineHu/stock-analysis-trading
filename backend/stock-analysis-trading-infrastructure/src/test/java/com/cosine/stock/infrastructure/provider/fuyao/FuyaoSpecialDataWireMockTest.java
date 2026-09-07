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
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S2（票 M3-02）：FuyaoClient 涨停官方口径三族端点（涨停池/炸板池/连板天梯，
 * endpoints-special-data.md §1/§2/§11）对 WireMock 复刻契约——请求形状
 * （X-api-key + page/size + date_ms 上海零点毫秒）、响应信封、错误码矩阵
 * （3002 未就绪→empty 零重试、4001 退避≤3、1xxx 零重试）。fixture 从
 * src/test/resources/fuyao/ 读取（契约快照的可执行形态）。
 */
class FuyaoSpecialDataWireMockTest {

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

    // ---------------- 涨停池（§1） ----------------

    @Test
    void limitUpPoolRequestShapeAndPaginationType() throws Exception {
        stub("/api/a-share/special-data/limit-up-pool", "limit-up-pool-ok.json");
        JsonNode data = client().limitUpPool("fk-test-123",
                new TsMillis(1756838400000L), new PageSize(2, 200)).orElseThrow();

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/limit-up-pool"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        // page/size 分页模型（契约避错要点：本端点不用 limit/offset）+ date_ms 毫秒戳
        assertThat(request.getUrl()).contains("page=2").contains("size=200")
                .contains("date_ms=1756838400000");

        // 响应形状：{timestamp, pagination{total,pages,size,page}, item[]} 原样透传
        assertThat(data.path("timestamp").asLong()).isEqualTo(1757150400000L);
        assertThat(data.path("pagination").path("total").asInt()).isEqualTo(3);
        assertThat(data.path("item").get(0).path("seal_money").asDouble()).isEqualTo(5.2e7);
        assertThat(data.path("item").get(0).path("continue_day_cnt").asInt()).isEqualTo(3);
        // null 保留不补零：continue_day_cnt=null 行原样为 null
        assertThat(data.path("item").get(1).path("continue_day_cnt").isNull()).isTrue();
        assertThat(data.path("item").get(1).hasNonNull("max_seal_money")).isFalse();
    }

    @Test
    void limitUpPoolOmitsDateMsWhenAbsent() throws Exception {
        stub("/api/a-share/special-data/limit-up-pool", "limit-up-pool-ok.json");
        client().limitUpPool("k", null, new PageSize(1, 50)).orElseThrow();
        String url = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/limit-up-pool"))).get(0)
                .getUrl();
        assertThat(url).contains("page=1").contains("size=50").doesNotContain("date_ms");
    }

    @Test
    void limitUpPoolNotReady3002ReturnsEmptyNoRetry() throws Exception {
        stub("/api/a-share/special-data/limit-up-pool", "error-3002.json");
        assertThat(client().limitUpPool("k", new TsMillis(1756838400000L),
                new PageSize(1, 200))).isEmpty();
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/limit-up-pool"))))
                .hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void limitUpPoolRateLimited4001RetriesWithBackoff() throws Exception {
        stub("/api/a-share/special-data/limit-up-pool", "error-4001.json");
        assertThatThrownBy(() -> client().limitUpPool("k", new TsMillis(1756838400000L),
                new PageSize(1, 200)))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> assertThat(((FuyaoException) e).upstreamCode()).isEqualTo(4001));
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/limit-up-pool"))))
                .hasSize(4);
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000),
                Duration.ofMillis(2000));
    }

    @Test
    void limitUpPoolBatchOverLimit1003CallerErrorNoRetry() throws Exception {
        stub("/api/a-share/special-data/limit-up-pool", "error-1003.json");
        assertThatThrownBy(() -> client().limitUpPool("k", new TsMillis(1756838400000L),
                new PageSize(1, 201)))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> {
                    FuyaoException fe = (FuyaoException) e;
                    assertThat(fe.upstreamCode()).isEqualTo(1003);
                    assertThat(fe.isCallerError()).isTrue();
                });
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/limit-up-pool"))))
                .hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    // ---------------- 炸板池（§11） ----------------

    @Test
    void limitBreakPoolRequestShapeAndOpenTimesPassthrough() throws Exception {
        stub("/api/a-share/special-data/limit-break-pool", "limit-break-pool-ok.json");
        JsonNode data = client().limitBreakPool("fk-test-123",
                new TsMillis(1756838400000L), new PageSize(1, 200)).orElseThrow();

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/limit-break-pool"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(request.getUrl()).contains("page=1").contains("size=200");
        assertThat(data.path("item").get(0).path("thscode").asText()).isEqualTo("600003.SH");
        assertThat(data.path("item").get(0).path("open_times").asInt()).isEqualTo(2);
        assertThat(data.path("item").get(0).path("turnover").isNull()).isTrue();
    }

    @Test
    void limitBreakPoolNotReady3002ReturnsEmpty() throws Exception {
        stub("/api/a-share/special-data/limit-break-pool", "error-3002.json");
        assertThat(client().limitBreakPool("k", new TsMillis(1756838400000L),
                new PageSize(1, 200))).isEmpty();
        assertThat(sleeps).isEmpty();
    }

    // ---------------- 连板天梯（§2） ----------------

    @Test
    void limitUpLadderNoParamsAndMatrixPassthrough() throws Exception {
        stub("/api/a-share/special-data/limit-up-ladder", "limit-up-ladder-ok.json");
        JsonNode data = client().limitUpLadder("fk-test-123").orElseThrow();

        var requests = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/limit-up-ladder")));
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(requests.get(0).getUrl()).doesNotContain("=");   // 无入参
        assertThat(data.path("window").path("length").asInt()).isEqualTo(30);
        assertThat(data.path("item")).hasSize(2);
        // 契约避错要点：缺梯队返回 [] 是正常行为；最近交易日 seal_nextday=null
        assertThat(data.path("item").get(0).path("boards").path("three_board").size()).isZero();
        assertThat(data.path("item").get(1).path("boards").path("three_board").get(0)
                .path("seal_nextday").isNull()).isTrue();
    }

    @Test
    void limitUpLadderNotReady3002ReturnsEmpty() throws Exception {
        stub("/api/a-share/special-data/limit-up-ladder", "error-3002.json");
        assertThat(client().limitUpLadder("k")).isEmpty();
        assertThat(sleeps).isEmpty();
    }

    // ---------------- 类型层防混用 ----------------

    @Test
    void poolEndpointsRejectLimitOffsetModelAtCompileLevel() {
        // page/size（PageSize）与 limit/offset（LimitOffset）在类型层互斥——
        // 下面误用无法编译（可执行契约演示，同票11 风格）：
        // client().limitUpPool("k", new TsMillis(1L), new LimitOffset(100, 0));
        assertThat(new PageSize(1, 200).size()).isEqualTo(200);
        assertThat(new TsMillis(1756838400000L).value()).isEqualTo(1756838400000L);
    }
}
