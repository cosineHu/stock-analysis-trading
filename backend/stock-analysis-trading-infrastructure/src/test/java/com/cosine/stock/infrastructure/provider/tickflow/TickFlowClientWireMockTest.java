package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.RateLimitTierTable;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S2（票10）：TickFlow 客户端对 WireMock 复刻上游契约——
 * 请求形状（/v1/klines/batch + query + x-api-key）、
 * tiers.yaml 限速语义（rpm×batch：batch 分块、rpm 拒绝）、错误路径。
 * 限速用固定 Clock（无 sleep），rpm=2×batch=1 的测试档位表。
 */
class TickFlowClientWireMockTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String DATA = """
            {"600519.SH": {"timestamp": [1767596400000],
              "open": [1480.0], "high": [1510.5], "low": [1477.1], "close": [1501.2],
              "volume": [51383.0], "amount": [7682100000.0]}}""";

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

    TickFlowClient client(RateLimitTierTable tiers, Clock clock) {
        return new TickFlowClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                tiers, "starter", clock);
    }

    /** 固定时钟：now 固定 T0，advance 手动推进。 */
    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-09-06T10:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    void stubBatchOk() {
        upstream.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":" + DATA + "}")));
    }

    @Test
    void requestShapeMatchesUpstreamContract() throws Exception {
        stubBatchOk();
        MutableClock clock = new MutableClock();
        JsonNode data = client(realTiers(), clock)
                .dailyBatch("sk-test-123", List.of("600519.SH"), 120, null, null);

        assertThat(data.path("600519.SH").path("close").get(0).asDouble()).isEqualTo(1501.2);

        var request = upstream.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch"))).get(0);
        assertThat(request.getHeader("x-api-key")).isEqualTo("sk-test-123");
        String query = request.getUrl();
        assertThat(query).contains("symbols=600519.SH");
        assertThat(query).contains("period=1d");
        assertThat(query).contains("count=120");
        assertThat(query).contains("adjust=none");
    }

    @Test
    void noKeyOmitsApiKeyHeader() {
        stubBatchOk();
        client(realTiers(), new MutableClock()).dailyBatch(null, List.of("600519.SH"), 10, null, null);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch"))).get(0)
                .getHeader("x-api-key")).isNull();
    }

    @Test
    void batchSizeSplitsIntoChunksPerTiersRule() {
        stubBatchOk();
        // batch=2：3 symbols → 2 次上游调用
        RateLimitTierTable tiers = TickFlowTiers.single("starter", TickFlowClient.CAP_KLINE_DAILY_BATCH, 60, 2);
        client(tiers, new MutableClock()).dailyBatch(null, List.of("A.SH", "B.SH", "C.SH"), 10, null, null);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch")))).hasSize(2);
    }

    @Test
    void rpmWindowFullThirdCallRejectedAndRecoversAfterWindow() {
        stubBatchOk();
        MutableClock clock = new MutableClock();
        // rpm=2：前两次放行，第三次（同窗）拒绝且未打上游；60s 后窗口滑出恢复
        RateLimitTierTable tiers = TickFlowTiers.single("starter", TickFlowClient.CAP_KLINE_DAILY_BATCH, 2, 1);
        TickFlowClient c = client(tiers, clock);

        c.dailyBatch(null, List.of("600519.SH"), 10, null, null);
        c.dailyBatch(null, List.of("600519.SH"), 10, null, null);
        assertThatThrownBy(() -> c.dailyBatch(null, List.of("600519.SH"), 10, null, null))
                .isInstanceOf(TickFlowException.class)
                .satisfies(e -> {
                    TickFlowException tf = (TickFlowException) e;
                    assertThat(tf.isRateLimited()).isTrue();
                    assertThat(tf.retryAt()).contains(Instant.parse("2026-09-06T10:01:00Z"));
                });
        // 拒绝不消耗上游：仍只有 2 次真实请求
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch")))).hasSize(2);

        clock.advance(Duration.ofSeconds(61));
        c.dailyBatch(null, List.of("600519.SH"), 10, null, null);
        assertThat(upstream.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch")))).hasSize(3);
    }

    @Test
    void upstreamErrorSurfaceAsTickFlowException() {
        upstream.stubFor(get(urlPathMatching("/v1/klines/batch.*"))
                .willReturn(aResponse().withStatus(503).withBody("upstream boom")));
        MutableClock clock = new MutableClock();
        assertThatThrownBy(() -> client(realTiers(), clock).dailyBatch("k", List.of("600519.SH"), 10, null, null))
                .isInstanceOf(TickFlowException.class)
                .satisfies(e -> assertThat(((TickFlowException) e).upstreamStatus()).contains(503));
    }

    @Test
    void tiersYamlParsesAllTiersWithBatchSemantics() {
        RateLimitTierTable table = realTiers();
        assertThat(table.tiers())
                .containsExactlyInAnyOrder("none", "free", "starter", "pro", "expert");
        assertThat(table.require("none", "kline.daily.batch").batch()).isEqualTo(100);
        assertThat(table.require("starter", "kline.daily.batch").rpm()).isEqualTo(30);
        assertThat(table.require("expert", "kline.daily.by_symbol").rpm()).isEqualTo(300);
    }

    /** [M30 修] >256KB 大响应：生产构造（16MB 上限）完整解析不误报。 */
    @Test
    void bigResponseBodyParsedWithProductionClientBuilder() throws Exception {
        // pad 字段把响应顶过默认 256KB 上限（normalizer 不读 pad，只认 data）
        String pad = "x".repeat(300 * 1024);
        upstream.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"pad\":\"" + pad + "\",\"data\":" + DATA + "}")));
        JsonNode data = new TickFlowClient(TickFlowBeans.tickFlowWebClient(upstream.baseUrl()),
                realTiers(), "starter", new MutableClock())
                .dailyBatch("k", List.of("600519.SH"), 10, null, null);
        assertThat(data.path("600519.SH").path("close").get(0).asDouble()).isEqualTo(1501.2);
    }

    /** 失败指纹锁定：默认构造（256KB）对大响应误报「status=200, body=」——历史缺陷形态。 */
    @Test
    void defaultClientBigBodyYieldsStatus200EmptyBodyMisattribution() {
        String pad = "x".repeat(300 * 1024);
        upstream.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"pad\":\"" + pad + "\",\"data\":" + DATA + "}")));
        TickFlowClient legacy = new TickFlowClient(
                WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                realTiers(), "starter", new MutableClock());
        assertThatThrownBy(() -> legacy.dailyBatch("k", List.of("600519.SH"), 10, null, null))
                .isInstanceOf(TickFlowException.class)
                .hasMessageContaining("status=200, body=");
    }

    RateLimitTierTable realTiers() {
        return TickFlowTiers.loadDefault();
    }
}
