package com.cosine.stock;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * M26-P2：盘前风向标 HTTP 面契约（`GET /api/market-recap/auction-benchmark`）。
 *
 * <p>对偶 {@link MarketRecapDragonTigerFlowTest}（同控制器孪生端点）：此前只有
 * {@code AuctionBenchmarkQryExeTest} 的单测（FuyaoClient/Kline 均为内联桩），
 * WireMock 全栈取数链、三条收益 enrich 的 HTTP 序列化形状、非交易日回退、
 * 空上游 no_data 与 400/401 都未被端到端验证过。
 *
 * <p>种子：kline 三分区（D_PREV/D0/LATEST）× 000001.SZ 三根——前收 10.0 →
 * D0 开 10 收 11 → LATEST 开 11 收 12。默认查询目标日 = 最近分区 LATEST（05-07），
 * 收益三值可精确手算；688981.SH 不种行（缺数 → 三值 null 如实，不造 0）。
 * 上游 payload {date, item[]}，item 行 {thscode, ticker, name, auction_pct, tags[]}。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MarketRecapAuctionBenchmarkFlowTest {

    static final LocalDate D_PREV = LocalDate.of(2026, 5, 5);
    static final LocalDate D0 = LocalDate.of(2026, 5, 6);
    static final LocalDate LATEST = LocalDate.of(2026, 5, 7);

    static final String BENCH_PATH = "/api/a-share/auction/short-term-benchmark";

    /**
     * LATEST 行收益手算：day0_oc = 12/11-1（当日开 11 收 12）、day0_pct = 12/11-1
     * （前收 = D0 收 11）；LATEST 是最近交易日、无次日分区 → d1_pct 如实 null。
     */
    static final double DAY0_OC = 12.0 / 11.0 - 1;
    static final double DAY0_PCT = 12.0 / 11.0 - 1;

    static final WireMockServer fuyao = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        fuyao.start();
    }

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("auction-bench-flow-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.fuyao.base-url", fuyao::baseUrl);
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.ai.report.enabled", () -> "false");
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @LocalServerPort
    int port;

    @Autowired
    ParquetKlineRepository klineRepository;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    SecretCrypto crypto;

    HttpClient alice;

    @BeforeAll
    void seedAndLogin() throws Exception {
        klineRepository.upsert(List.of(
                new KlineRow("000001.SZ", D_PREV, 10.0, 10.1, 9.9, 10.0, 1_000_000.0, 5e7),
                new KlineRow("000001.SZ", D0, 10.0, 11.2, 9.8, 11.0, 1_000_000.0, 5e7),
                new KlineRow("000001.SZ", LATEST, 11.0, 12.3, 10.9, 12.0, 1_000_000.0, 5e7)));
        var enc = crypto.encrypt("fk-m26-bench-key");
        jdbc.update("INSERT INTO sys_data_source_pool (provider, label, ciphertext, iv, "
                        + "auth_tag, key_version, enabled) VALUES ('fuyao','m26-test',?,?,?,?,true)",
                enc.ciphertext(), enc.iv(), enc.authTag(), enc.keyVersion());
        alice = Api.loginClient(port, "m26bench");
    }

    /** fuyao 风向标 stub（date 精确匹配 + item 行含 tags 数组）。 */
    private void stubBench(LocalDate date, String items) {
        fuyao.stubFor(get(urlPathEqualTo(BENCH_PATH))
                .withQueryParam("date", equalTo(date.toString()))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"req-bench","data":{
                                  "date":"%s","item":[%s]}}
                                """.formatted(date, items))));
    }

    private static final String FULL_ROW = """
            {"thscode":"000001.SZ","ticker":"000001","name":"平安银行",
             "auction_pct":1.23,"tags":["社保重仓","破净"]}
            """;
    private static final String BARE_ROW = """
            {"thscode":"688981.SH","ticker":"688981","name":"中芯国际",
             "auction_pct":-0.5,"tags":[]}
            """;

    private JsonNode bench(String date) throws Exception {
        String qs = date == null ? "" : "?date=" + date;
        return Api.call(port, alice, "GET", "/api/market-recap/auction-benchmark" + qs);
    }

    /** 全栈主路径：state/trade_date/count + 三条收益 enrich + tags/auction_pct 透传。 */
    @Test
    @Order(1)
    void auctionBenchmarkEnrichesGainsOverHttp() throws Exception {
        fuyao.resetAll();
        stubBench(LATEST, FULL_ROW + "," + BARE_ROW);
        JsonNode resp = bench(null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/state").asText()).isEqualTo("ok");
        // trade_date 取 payload 的 date 字段（上游自报口径），非请求参数
        assertThat(resp.at("/body/trade_date").asText()).isEqualTo(LATEST.toString());
        assertThat(resp.at("/body/count").asInt()).isEqualTo(2);

        JsonNode full = resp.at("/body/items/0");
        assertThat(full.get("thscode").asText()).isEqualTo("000001.SZ");
        assertThat(full.get("auction_pct").asDouble()).isEqualTo(1.23);
        assertThat(full.get("tags").size()).isEqualTo(2);
        assertThat(full.at("/tags/0").asText()).isEqualTo("社保重仓");
        // 两条真实收益（本地日K）：开 11 收 12 / 前收 11；最近交易日无次日 → d1 null
        assertThat(full.get("day0_oc").asDouble()).isCloseTo(DAY0_OC, within(1e-9));
        assertThat(full.get("day0_pct").asDouble()).isCloseTo(DAY0_PCT, within(1e-9));
        assertThat(full.get("d1_pct").isNull()).isTrue();

        JsonNode bare = resp.at("/body/items/1");
        assertThat(bare.get("thscode").asText()).isEqualTo("688981.SH");
        assertThat(bare.get("auction_pct").asDouble()).isEqualTo(-0.5);
        // 本地无该标的行 → 三值 null 如实（不造 0，裸 NaN 不直出）
        assertThat(bare.get("day0_oc").isNull()).isTrue();
        assertThat(bare.get("day0_pct").isNull()).isTrue();
        assertThat(bare.get("d1_pct").isNull()).isTrue();
    }

    /** 显式历史日直查：d1_pct 有次日分区 → 有值（覆盖「有次日」分支）。 */
    @Test
    @Order(2)
    void explicitDateQueriesSamePath() throws Exception {
        fuyao.resetAll();
        stubBench(D0, FULL_ROW);
        JsonNode resp = bench(D0.toString());
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/state").asText()).isEqualTo("ok");
        assertThat(resp.at("/body/requested_date").asText()).isEqualTo(D0.toString());
        assertThat(resp.at("/body/items").size()).isEqualTo(1);
        // D0（05-06）：开 10 收 11 / 前收 10 / 次日（LATEST）收 12
        JsonNode full = resp.at("/body/items/0");
        assertThat(full.get("day0_oc").asDouble()).isCloseTo(0.1, within(1e-9));
        assertThat(full.get("day0_pct").asDouble()).isCloseTo(0.1, within(1e-9));
        assertThat(full.get("d1_pct").asDouble()).isCloseTo(12.0 / 11.0 - 1, within(1e-9));
    }

    /** 非交易日（code=1002 caller error）→ 沿本地交易日回退，state=fallback_prev。 */
    @Test
    @Order(3)
    void nonTradingDayFallsBackAndLabelsState() throws Exception {
        fuyao.resetAll();
        stubBench(LATEST, FULL_ROW);
        // 先注册 LATEST 通用桩，再注册周六专用桩（WireMock 后注册优先，顺序反了会被遮蔽）
        LocalDate saturday = LocalDate.of(2026, 5, 9);
        fuyao.stubFor(get(urlPathEqualTo(BENCH_PATH))
                .withQueryParam("date", equalTo(saturday.toString()))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":1002,\"message\":\"非交易日\",\"request_id\":\"r\"}")));
        JsonNode resp = bench(saturday.toString());
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/state").asText()).isEqualTo("fallback_prev");
        assertThat(resp.at("/body/requested_date").asText()).isEqualTo(saturday.toString());
        assertThat(resp.at("/body/trade_date").asText()).isEqualTo(LATEST.toString());
        assertThat(resp.at("/body/items/0/thscode").asText()).isEqualTo("000001.SZ");
    }

    /** 上游 item 恒空 → 回退窗口耗尽 → state=no_data（HTTP 恒 200）。 */
    @Test
    @Order(4)
    void emptyUpstreamYieldsNoDataState() throws Exception {
        fuyao.resetAll();
        fuyao.stubFor(get(urlPathEqualTo(BENCH_PATH))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r","data":{"date":null,"item":[]}}
                                """)));
        JsonNode resp = bench(null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/state").asText()).isEqualTo("no_data");
        assertThat(resp.at("/body/message").asText()).contains("风向标无数据");
    }

    /** 非法 date → 400（COLA BizException）；未登录 → 401。 */
    @Test
    @Order(5)
    void badDateAndAnonymous() throws Exception {
        JsonNode bad = bench("not-a-date");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        JsonNode anon = Api.call(port, Api.newClient(), "GET",
                "/api/market-recap/auction-benchmark");
        assertThat(anon.get("status").asInt()).isEqualTo(401);
    }
}
