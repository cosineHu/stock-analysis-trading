package com.cosine.stock.infrastructure.provider.fuyao;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S2（票11）：FuyaoClient 对 WireMock 复刻 docs/api/ 契约——
 * 请求形状（X-api-key 头 + query）、信封 {code,message,request_id,data}、
 * 错误码矩阵（4001 退避≤3、1xxx/2xxx 零重试、3002 未就绪不补零）。
 * fixture 从 src/test/resources/fuyao/ 读取（契约快照的可执行形态）；
 * 退避用记录型 Sleeper（虚拟时间，无真实 sleep）。
 */
class FuyaoClientWireMockTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Path FIXTURES = Path.of("src/test/resources/fuyao");

    WireMockServer upstream;
    List<Duration> sleeps;

    @BeforeEach
    void start() throws Exception {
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

    String fixture(String name) throws Exception {
        return Files.readString(FIXTURES.resolve(name));
    }

    void stub(String path, String bodyFile) throws Exception {
        upstream.stubFor(get(urlPathEqualTo(path))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(fixture(bodyFile))));
    }

    // ---------------- happy path + 请求形状 ----------------

    @Test
    void historicalKlineRequestShapeMatchesContract() throws Exception {
        stub("/api/a-share/prices/historical", "historical-ok.json");
        Optional<JsonNode> data = client().historicalDailyKline("fk-test-123", "600519.SH",
                new TsMillis(1716105600000L), new TsMillis(1747641600000L), FuyaoClient.Adjust.FORWARD);

        assertThat(data).isPresent();
        assertThat(data.get().path("item")).hasSize(2);
        assertThat(data.get().path("item").get(1).path("close_price").asDouble()).isEqualTo(1498.8);

        var request = upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/prices/historical"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        String query = request.getUrl();
        assertThat(query).contains("thscode=600519.SH");
        assertThat(query).contains("interval=1d");
        assertThat(query).contains("start=1716105600000");
        assertThat(query).contains("end=1747641600000");
        assertThat(query).contains("adjust=forward");
    }

    @Test
    void nullFieldsPassThroughUnchanged_NoZeroFill() throws Exception {
        stub("/api/a-share/prices/historical", "historical-ok.json");
        JsonNode data = client().historicalDailyKline("k", "600519.SH",
                new TsMillis(1716105600000L), new TsMillis(1747641600000L), FuyaoClient.Adjust.NONE).orElseThrow();
        // turnover=null（未披露）必须原样为 null，不得变 0
        assertThat(data.path("item").get(0).path("turnover").isNull()).isTrue();
        assertThat(data.path("item").get(0).path("turnover").asDouble(0.0)).isEqualTo(0.0);
        assertThat(data.path("item").get(0).hasNonNull("turnover")).isFalse();
    }

    @Test
    void snapshotBatchModeRequestShapeAndReadinessTimestampSemantics() throws Exception {
        stub("/api/a-share/prices/snapshot", "snapshot-batch-ok.json");
        JsonNode data = client().snapshot("fk-test-123", List.of("600519.SH", "000001.SZ")).orElseThrow();

        var request = upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/prices/snapshot"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(request.getUrl()).contains("thscodes=600519.SH,000001.SZ");

        // 契约：批量模式 timestamp=null（就绪时间仅新鲜度判断，客户端不造时间）
        assertThat(data.path("timestamp").isNull()).isTrue();
        assertThat(data.path("item").get(0).path("thscode").asText()).isEqualTo("600519.SH");
        assertThat(data.path("item").get(0).path("price_change_ratio_pct").asDouble()).isEqualTo(1.74);
    }

    @Test
    void snapshotAllMarketUsesLimitOffsetPagination() throws Exception {
        stub("/api/a-share/prices/snapshot", "snapshot-page-ok.json");
        JsonNode data = client().snapshotAllMarket("k", new LimitOffset(100, 0)).orElseThrow();

        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/prices/snapshot"))).get(0)
                .getUrl()).contains("limit=100").contains("offset=0");
        // 分页模式 timestamp=最新有效时间（就绪时间原样透传）
        assertThat(data.path("timestamp").asLong()).isEqualTo(1757150400000L);
    }

    // ---------------- 错误码矩阵 ----------------

    @Test
    void rateLimited4001RetriesWithExponentialBackoffThenFails() throws Exception {
        stub("/api/a-share/prices/historical", "error-4001.json");
        assertThatThrownBy(() -> client().historicalDailyKline("k", "600519.SH",
                new TsMillis(1716105600000L), new TsMillis(1747641600000L), FuyaoClient.Adjust.FORWARD))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> {
                    FuyaoException fe = (FuyaoException) e;
                    assertThat(fe.upstreamCode()).isEqualTo(4001);
                    assertThat(fe.isCallerError()).isFalse();
                    assertThat(fe.requestId()).contains("req-429-001");
                });

        // 4 次尝试（初试 + 3 次退避重试，§12.11 ≤3 次重试），退避 500ms → 1000ms → 2000ms
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/prices/historical")))).hasSize(4);
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000), Duration.ofMillis(2000));
    }

    @Test
    void rateLimited4001TwiceThenSuccessSucceedsOnThirdAttempt() throws Exception {
        String body4001 = fixture("error-4001.json");
        String bodyOk = fixture("historical-ok.json");
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/prices/historical"))
                .inScenario("429").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(body4001))
                .willSetStateTo("retry1"));
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/prices/historical"))
                .inScenario("429").whenScenarioStateIs("retry1")
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(body4001))
                .willSetStateTo("retry2"));
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/prices/historical"))
                .inScenario("429").whenScenarioStateIs("retry2")
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(bodyOk)));

        Optional<JsonNode> data = client().historicalDailyKline("k", "600519.SH",
                new TsMillis(1716105600000L), new TsMillis(1747641600000L), FuyaoClient.Adjust.FORWARD);

        assertThat(data).isPresent();
        assertThat(data.get().path("item")).hasSize(2);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/prices/historical")))).hasSize(3);
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000));
    }

    @Test
    void callerError1001FailsImmediatelySingleCallNoRetry() throws Exception {
        stub("/api/a-share/prices/historical", "error-1001.json");
        assertThatThrownBy(() -> client().historicalDailyKline("k", "600519.SH",
                new TsMillis(1716105600000L), new TsMillis(1747641600000L), FuyaoClient.Adjust.FORWARD))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> {
                    FuyaoException fe = (FuyaoException) e;
                    assertThat(fe.upstreamCode()).isEqualTo(1001);
                    assertThat(fe.isCallerError()).isTrue();
                });
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/prices/historical")))).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void authError2001FailsImmediatelySingleCallNoRetry() throws Exception {
        stub("/api/a-share/prices/historical", "error-2001.json");
        assertThatThrownBy(() -> client().historicalDailyKline("k", "600519.SH",
                new TsMillis(1716105600000L), new TsMillis(1747641600000L), FuyaoClient.Adjust.FORWARD))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> assertThat(((FuyaoException) e).upstreamCode()).isEqualTo(2001));
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/prices/historical")))).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void notReady3002ReturnsEmptyWithoutZeroFill() throws Exception {
        stub("/api/a-share/prices/historical", "error-3002.json");
        Optional<JsonNode> data = client().historicalDailyKline("k", "600519.SH",
                new TsMillis(1716105600000L), new TsMillis(1747641600000L), FuyaoClient.Adjust.FORWARD);

        // 未就绪语义：empty，无重试、无伪造数据
        assertThat(data).isEmpty();
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/prices/historical")))).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    // ---------------- 估值快照（票 M2-08） ----------------

    @Test
    void valuationsSnapshotRequestShapeAndItemPassthrough() throws Exception {
        stub("/api/a-share/valuations/snapshot", "valuations-ok.json");
        JsonNode data = client().valuationsSnapshot("fk-test-123",
                List.of("600001.SH", "000001.SZ")).orElseThrow();

        var request = upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/valuations/snapshot"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(request.getUrl()).contains("thscodes=600001.SH,000001.SZ");

        // item 原样透传：null = 未披露不补零；数值字符串形态保留给 normalizer 容错
        assertThat(data.path("item")).hasSize(2);
        assertThat(data.path("item").get(0).path("pe_ttm").asDouble()).isEqualTo(15.5);
        assertThat(data.path("item").get(0).path("pcf_ttm").isNull()).isTrue();
        assertThat(data.path("item").get(1).path("pb_mrq").asText()).isEqualTo("3.42");
    }

    @Test
    void valuationsBatchOverLimit1003CallerErrorNoRetry() throws Exception {
        stub("/api/a-share/valuations/snapshot", "error-1003.json");
        List<String> overLimit = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            overLimit.add(String.format("%06d.SH", 600000 + i));
        }
        assertThatThrownBy(() -> client().valuationsSnapshot("k", overLimit))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> {
                    FuyaoException fe = (FuyaoException) e;
                    assertThat(fe.upstreamCode()).isEqualTo(1003);
                    assertThat(fe.isCallerError()).isTrue();
                });
        // 1xxx 调用方错误零重试：单次调用即抛
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/valuations/snapshot")))).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void valuationsNotReady3002ReturnsEmpty() throws Exception {
        stub("/api/a-share/valuations/snapshot", "error-3002.json");
        Optional<JsonNode> data = client().valuationsSnapshot("k", List.of("600001.SH"));

        assertThat(data).isEmpty();
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/api/a-share/valuations/snapshot")))).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    // ---------------- 类型层防混用（API 形状锁定） ----------------

    @Test
    void typedParamsPreventMixingTimeAndPaginationFormsAtCompileLevel() {
        // 时间形态：TsMillis（ms）是唯一能传给 historical 的 start/end；
        // 分页模型：LimitOffset / PageSize 各自封闭，方法签名互不收编。
        // 下面两行演示误用无法编译（保持注释作为可执行契约演示）：
        // client().historicalDailyKline("k", "600519.SH", new LimitOffset(1, 0), new PageSize(1, 1), null);
        // client().snapshotAllMarket("k", new TsMillis(1L));
        assertThat(new TsMillis(1716105600000L).value()).isEqualTo(1716105600000L);
        assertThat(new LimitOffset(100, 0).limit()).isEqualTo(100);
        assertThat(new PageSize(2, 50).size()).isEqualTo(50);
    }
}
