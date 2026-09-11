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
 * §10.11 基金 MVP：FuyaoFundClient 三端点（endpoints-fund.md §1 profile/detail、
 * §3 performance/nav、§6 market/snapshot）对 WireMock 复刻契约——请求形状
 * （X-api-key + fund_type/thscode/range/nav_type 逗号编码）、响应信封透传、
 * 错误码矩阵（3002 未就绪→empty 零重试；3001/3004 调用方错误零重试；
 * 4001 退避 ≤3）。fixture 从 src/test/resources/fuyao/ 读取（契约快照的可执行形态）。
 */
class FuyaoFundWireMockTest {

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

    FuyaoFundClient client() {
        return new FuyaoFundClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(),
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

    private long hits(String path) {
        return upstream.findAll(getRequestedFor(urlPathEqualTo(path))).size();
    }

    // ---------------- 请求形状 + 透传 ----------------

    @Test
    void profileRequestShapeAndPassthrough() throws Exception {
        stub("/api/fund/profile/detail", "fund-profile-ok.json");
        Optional<JsonNode> data = client().profileDetail("fk-test-123",
                FuyaoFundClient.FundType.EXCHANGE, "159915.SZ");

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/fund/profile/detail"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(request.getUrl()).contains("fund_type=exchange");
        assertThat(request.getUrl()).contains("thscode=159915.SZ");

        assertThat(data).isPresent();
        JsonNode item = data.get().path("item").get(0);
        assertThat(item.path("fund_name").asText()).isEqualTo("易方达创业板ETF");
        assertThat(item.path("mgmt_name").asText()).contains("易方达");
        assertThat(item.path("fund_scale").asDouble()).isEqualTo(42.83);
        assertThat(item.path("manager_info").get(0).path("tenure_return_pct").asDouble())
                .isEqualTo(38.52);
    }

    @Test
    void navRequestShapeWithRangeAndEncodedNavType() throws Exception {
        stub("/api/fund/performance/nav", "fund-nav-ok.json");
        Optional<JsonNode> data = client().nav("k", FuyaoFundClient.FundType.OTC,
                "025480.OF", "year", "unit,adj");

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/fund/performance/nav"))).get(0);
        assertThat(request.getUrl()).contains("fund_type=otc");
        assertThat(request.getUrl()).contains("thscode=025480.OF");
        assertThat(request.getUrl()).contains("range=year");
        // nav_type 逗号参数在位（UriBuilder 线上自动百分号编码 %2C；WireMock
        // getUrl 回读解码形态——契约避错要点：手写 URL 需正确编码）
        assertThat(request.getUrl()).contains("nav_type=unit,adj");

        assertThat(data).isPresent();
        JsonNode points = data.get().path("item");
        assertThat(points).hasSize(2);
        // nav_date 上游实测为毫秒 Unix 时间戳（契约未标注类型）——原样透传，
        // CN 日历日归一在 app 层 FundQryExe.navDateText
        assertThat(points.get(0).path("nav_date").asLong()).isEqualTo(1786377600000L);
        assertThat(points.get(1).path("unit_nav").asDouble()).isEqualTo(2.103);
        assertThat(points.get(1).path("adj_nav").isNull()).isTrue();
    }

    @Test
    void navOmitsOptionalParamsWhenNull() throws Exception {
        stub("/api/fund/performance/nav", "fund-nav-ok.json");
        client().nav("k", FuyaoFundClient.FundType.EXCHANGE, "159915.SZ", null, null);

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/fund/performance/nav"))).get(0);
        // range/nav_type 缺省不传（省略 range 只返回最新点）
        assertThat(request.getUrl()).doesNotContain("range=");
        assertThat(request.getUrl()).doesNotContain("nav_type=");
    }

    @Test
    void snapshotRequestShapeAndPassthrough() throws Exception {
        stub("/api/fund/market/snapshot", "fund-snapshot-ok.json");
        Optional<JsonNode> data = client().marketSnapshot("k", "159915.SZ");

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/fund/market/snapshot"))).get(0);
        // 单 thscode，无 fund_type 参数（服务端按 thscode 识别 ETF/LOF）
        assertThat(request.getUrl()).contains("thscode=159915.SZ");
        assertThat(request.getUrl()).doesNotContain("fund_type=");

        assertThat(data).isPresent();
        JsonNode item = data.get().path("item").get(0);
        assertThat(item.path("last_price").asDouble()).isEqualTo(2.115);
        assertThat(item.path("price_change_ratio_pct").asDouble()).isEqualTo(0.57);
        assertThat(item.path("prev_price").asDouble()).isEqualTo(2.103);
    }

    // ---------------- 错误码矩阵 ----------------

    @Test
    void notReady3002ReturnsEmptyNoRetry() throws Exception {
        stub("/api/fund/profile/detail", "error-3002.json");
        assertThat(client().profileDetail("k", FuyaoFundClient.FundType.EXCHANGE, "159915.SZ"))
                .isEmpty();
        assertThat(hits("/api/fund/profile/detail")).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void fundNotFound3001CallerErrorZeroRetry() throws Exception {
        stub("/api/fund/profile/detail", "error-1001.json");   // 1001 同走调用方错误面
        assertThatThrownBy(() -> client().profileDetail("k",
                FuyaoFundClient.FundType.EXCHANGE, "999999.SZ"))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> assertThat(((FuyaoException) e).isCallerError()).isTrue());
        assertThat(hits("/api/fund/profile/detail")).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void unsupported3004CallerErrorZeroRetry() throws Exception {
        stub("/api/fund/market/snapshot", "error-3004.json");
        // 场外基金无场内行情 → 上游 3004 调用方错误（契约：不重试）
        assertThatThrownBy(() -> client().marketSnapshot("k", "025480.OF"))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> {
                    FuyaoException fe = (FuyaoException) e;
                    assertThat(fe.upstreamCode()).isEqualTo(3004);
                    assertThat(fe.isCallerError()).isTrue();
                });
        assertThat(hits("/api/fund/market/snapshot")).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void rateLimited4001RetriesWithBackoff() throws Exception {
        stub("/api/fund/performance/nav", "error-4001.json");
        assertThatThrownBy(() -> client().nav("k", FuyaoFundClient.FundType.EXCHANGE,
                "159915.SZ", "year", "unit"))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> assertThat(((FuyaoException) e).upstreamCode()).isEqualTo(4001));
        assertThat(hits("/api/fund/performance/nav")).isEqualTo(4);
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000),
                Duration.ofMillis(2000));
    }
}
