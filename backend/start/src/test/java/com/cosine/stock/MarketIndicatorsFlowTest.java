package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.app.market.executor.MarketIndicatorsExe;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * S1（票 M2-05）：市场级派生指标端到端。
 * WireMock 假 TickFlow（两标的 × 两日K）→ enriched 种子（D1 直写 enriched 分区）→
 * 市场指标 exe 先算 D1（活跃指数基点 1000）→ ADMIN POST rerun（管道接 market-indicators
 * 步骤，权重随执行用户解析）→ GET /api/market/indicators/latest 出 D2 快照
 * （宽度/集中度/温度/活跃指数续算）→ as-of date= 与 from..to 区间查询 →
 * PUT /api/settings/user/market.temperature.weights 用户级覆盖 + rerun → 温度即时变化 →
 * 非法权重 rerun fail-closed（job FAILED、上一份好快照保留）。未登录 401。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MarketIndicatorsFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    static final LocalDate DAY1 = LocalDate.of(2026, 9, 3);
    static final LocalDate DAY2 = LocalDate.of(2026, 9, 4);

    static final WireMockServer fuyao = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
    static final WireMockServer tickflow = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        fuyao.start();
        tickflow.start();
    }

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("market-indicators-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.fuyao.base-url", fuyao::baseUrl);
        registry.add("app.data.tickflow.base-url", tickflow::baseUrl);
        registry.add("app.data.tickflow.tier", () -> "starter");
        registry.add("app.pipeline.enabled", () -> "false");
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
    MarketIndicatorsExe marketIndicatorsExe;

    @Autowired
    JdbcTemplate jdbc;

    HttpClient admin;

    @BeforeAll
    void stubUpstreams() {
        long day1Ms = DAY1.atStartOfDay(CN).toInstant().toEpochMilli();
        long day2Ms = DAY2.atStartOfDay(CN).toInstant().toEpochMilli();

        // TickFlow 日K：600519 日2 +10%（主板涨停 → 连板计数 1）；000001 日2 +5%
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":{
                                  "600519.SH":{"timestamp":[%d,%d],
                                    "open":[10.0,10.0],"high":[10.1,11.1],"low":[9.9,10.0],
                                    "close":[10.0,11.0],"volume":[100.0,120.0],"amount":[1000.0,1300.0]},
                                  "000001.SZ":{"timestamp":[%d,%d],
                                    "open":[10.0,10.0],"high":[10.1,10.6],"low":[9.9,10.0],
                                    "close":[10.0,10.5],"volume":[100.0,110.0],"amount":[1000.0,1100.0]}}}
                                """.formatted(day1Ms, day2Ms, day1Ms, day2Ms))));

        // 复权双源：两侧均无事件 → 差异率 0
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/ex_factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":{}}")));
        fuyao.stubFor(get(urlPathEqualTo("/api/a-share/corporate-actions/adjustment-factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"message\":\"ok\",\"request_id\":\"r1\","
                                + "\"data\":{\"thscode\":\"600519.SH\",\"item\":[]}}")));
    }

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    Resp call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(
                    jsonBody == null ? "" : jsonBody));
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(
                    jsonBody == null ? "" : jsonBody));
            default -> builder.GET();
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(raw.statusCode(), raw.body() == null || raw.body().isEmpty()
                ? null : JSON.readTree(raw.body()));
    }

    HttpClient loginClient(String username) throws Exception {
        HttpClient c = client();
        call(c, "POST", "/api/auth/register",
                "{\"username\":\"%s\",\"password\":\"secret123\"}".formatted(username));
        Resp login = call(c, "POST", "/api/auth/login",
                "{\"username\":\"%s\",\"password\":\"secret123\"}".formatted(username));
        assertThat(login.status()).isEqualTo(200);
        return c;
    }

    /** enriched 行组装（无复权场景 raw=adjusted）。 */
    static EnrichedRow enriched(String symbol, LocalDate date, double prev, double close,
                                double amount, int limitUps) {
        KlineRow k = new KlineRow(symbol, date, prev,
                Math.max(prev, close) * 1.01, Math.min(prev, close) * 0.99,
                close, 100.0, amount);
        return EnrichedRow.builder(k, k).streaks(new LimitStreak(limitUps, 0)).build();
    }

    @Test
    @Order(1)
    void unauthenticatedRejected401() throws Exception {
        Resp resp = call(client(), "GET", "/api/market/indicators/latest", null);
        assertThat(resp.status()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void seedDay1EnrichedAndMarketSnapshotAsActiveIndexBaseline() throws Exception {
        // 注册/登录提前：首注册用户 = ADMIN（管道借用其权重链），Order3 起复用
        admin = loginClient("mkadmin");
        loginClient("mkuser");

        // enriched D1 分区直写（管道重算值与之一致：无复权因子、平价无连板）
        var enrichedRepo = new ParquetEnrichedRepository(dataDir.toAbsolutePath().toString());
        enrichedRepo.upsert(List.of(
                enriched("600519.SH", DAY1, 10.0, 10.0, 1000.0, 0),
                enriched("000001.SZ", DAY1, 10.0, 10.0, 1000.0, 0)));

        long adminId = jdbc.queryForObject(
                "SELECT id FROM users WHERE username = ?", Long.class, "mkadmin");
        var day1 = marketIndicatorsExe.compute(DAY1, adminId);
        assertThat(day1).isPresent();
        // 无回看历史：活跃指数取基点 1000；温度 = 可用子分（趋势 0 + 投机 0）重归一 → 0
        assertThat(day1.orElseThrow().indicators().activeMarketIndex()).isEqualTo(1000.0);
        assertThat(day1.orElseThrow().indicators().temperature().score()).isCloseTo(0.0, within(1e-9));
    }

    @Test
    @Order(3)
    void postMarketRerunComputesDay2AndLatestEndpointServesIt() throws Exception {
        // 复权同步走全局键链（票18 §9.7-C）：把 fuyao key 捐入系统池
        Resp createSource = call(admin, "POST", "/api/settings/datasources",
                "{\"name\":\"fy-pool\",\"provider\":\"fuyao\",\"tier\":\"standard\",\"apiKey\":\"fy-key\"}");
        assertThat(createSource.status()).isEqualTo(200);
        Long sourceId = jdbc.queryForObject(
                "SELECT id FROM user_data_sources WHERE name = 'fy-pool'", Long.class);
        assertThat(call(admin, "POST", "/api/settings/datasources/" + sourceId + "/donate", null)
                .status()).isEqualTo(200);

        Resp rerun = call(admin, "POST", "/api/data/pipeline/post-market/rerun", null);
        assertThat(rerun.status()).isEqualTo(200);
        assertThat(rerun.body().at("/data/status").asText()).isEqualTo("SUCCEEDED");

        // latest：D2 快照——宽度 / 集中度 / 温度（默认均衡权重 41.25）/ 活跃指数续算
        Resp latest = call(admin, "GET", "/api/market/indicators/latest", null);
        assertThat(latest.status()).isEqualTo(200);
        JsonNode data = latest.body().at("/data");
        assertThat(data.get("date").asText()).isEqualTo(DAY2.toString());
        assertThat(data.at("/indicators/breadth/total").asInt()).isEqualTo(2);
        assertThat(data.at("/indicators/breadth/advancingCount").asInt()).isEqualTo(2);
        assertThat(data.at("/indicators/breadth/changeKnownCount").asInt()).isEqualTo(2);
        assertThat(data.at("/indicators/breadth/aboveMa20Ratio").asDouble()).isCloseTo(0.0, within(1e-9));
        // ≤10 家上涨/有额 → 头部占比恒 1.0（公式性质）
        assertThat(data.at("/indicators/concentration/top10PctGainShare").asDouble())
                .isCloseTo(1.0, within(1e-9));
        assertThat(data.at("/indicators/concentration/top10AmountShare").asDouble())
                .isCloseTo(1.0, within(1e-9));
        assertThat(data.at("/indicators/temperature/trendBreadthScore").asDouble())
                .isCloseTo(0.0, within(1e-9));
        assertThat(data.at("/indicators/temperature/advanceParticipationScore").asDouble())
                .isCloseTo(100.0, within(1e-9));
        assertThat(data.at("/indicators/temperature/liquidityScore").asDouble())
                .isCloseTo(60.0, within(1e-9));   // 2400/2000=1.2 → /2 满分制 60
        assertThat(data.at("/indicators/temperature/speculationScore").asDouble())
                .isCloseTo(5.0, within(1e-9));    // 1 家涨停×5
        assertThat(data.at("/indicators/temperature/score").asDouble())
                .isCloseTo(41.25, within(1e-9));
        assertThat(data.at("/indicators/activeMarketIndex").asDouble())
                .isCloseTo(1000.0 * (1300 * 1.10 + 1100 * 1.05) / 2400.0, within(1e-6));
    }

    @Test
    @Order(4)
    void asOfAndRangeQueriesServePersistedSnapshots() throws Exception {
        Resp asOfDay1 = call(admin, "GET", "/api/market/indicators/latest?date=" + DAY1, null);
        assertThat(asOfDay1.status()).isEqualTo(200);
        assertThat(asOfDay1.body().at("/data/date").asText()).isEqualTo(DAY1.toString());
        assertThat(asOfDay1.body().at("/data/indicators/activeMarketIndex").asDouble())
                .isCloseTo(1000.0, within(1e-9));

        Resp range = call(admin, "GET",
                "/api/market/indicators?from=" + DAY1 + "&to=" + DAY2, null);
        assertThat(range.status()).isEqualTo(200);
        assertThat(range.body().at("/data").size()).isEqualTo(2);
        assertThat(range.body().at("/data/0/date").asText()).isEqualTo(DAY1.toString());
        assertThat(range.body().at("/data/1/date").asText()).isEqualTo(DAY2.toString());
    }

    @Test
    @Order(5)
    void userLevelWeightsOverrideTakesEffectOnRerunImmediately() throws Exception {
        Resp put = call(admin, "PUT", "/api/settings/user/market.temperature.weights",
                "{\"value\":\"{\\\"trendBreadth\\\":100,\\\"advanceParticipation\\\":0,"
                        + "\\\"liquidity\\\":0,\\\"speculation\\\":0}\"}");
        assertThat(put.status()).isEqualTo(200);

        Resp rerun = call(admin, "POST", "/api/data/pipeline/post-market/rerun?forced=true", null);
        assertThat(rerun.body().at("/data/status").asText()).isEqualTo("SUCCEEDED");

        Resp latest = call(admin, "GET", "/api/market/indicators/latest", null);
        JsonNode temperature = latest.body().at("/data/indicators/temperature");
        // 全押趋势广度：温度 ≡ 趋势子分 0（原 41.25 → 即时变化）；活跃指数不受权重影响
        assertThat(temperature.get("score").asDouble()).isCloseTo(0.0, within(1e-9));
        assertThat(latest.body().at("/data/indicators/activeMarketIndex").asDouble())
                .isCloseTo(1000.0 * (1300 * 1.10 + 1100 * 1.05) / 2400.0, within(1e-6));
    }

    @Test
    @Order(6)
    void invalidWeightsFailClosedAndKeepLastGoodSnapshot() throws Exception {
        Resp put = call(admin, "PUT", "/api/settings/user/market.temperature.weights",
                "{\"value\":\"{\\\"trendBreadth\\\":-1,\\\"advanceParticipation\\\":0,"
                        + "\\\"liquidity\\\":0,\\\"speculation\\\":0}\"}");
        assertThat(put.status()).isEqualTo(200);   // JSON 形状合法即入库，计算时 fail-closed

        Resp rerun = call(admin, "POST", "/api/data/pipeline/post-market/rerun?forced=true", null);
        assertThat(rerun.body().at("/data/status").asText()).isEqualTo("FAILED");
        assertThat(rerun.body().at("/data/errorSummary").asText()).contains("权重配置不合法");

        // 上一份好快照保留（温度 0 = Order5 的全押趋势覆盖结果）
        Resp latest = call(admin, "GET", "/api/market/indicators/latest", null);
        assertThat(latest.body().at("/data/date").asText()).isEqualTo(DAY2.toString());
        assertThat(latest.body().at("/data/indicators/temperature/score").asDouble())
                .isCloseTo(0.0, within(1e-9));
    }

    record Resp(int status, JsonNode body) {
    }
}
