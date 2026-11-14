package com.cosine.stock;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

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

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票14）：复权双源合并全链路。
 * WireMock 假 fuyao（corporate-actions 事件流）+ 假 TickFlow（ex_factors）→
 * 预置本地未复权日K（除权前收盘）→ ADMIN POST /api/data/adjustment/sync →
 * 响应含并集/因子落盘/差异计数；GET discrepancies 超阈值告警与阈值内静默均可查、
 * 可查两源因子；adj_factor/all.parquet 落盘（TSP 布局）；
 * 阈值经 config 覆盖后重跑即生效（AC4：差异 98bps 在阈值 5000bps 下转为静默）。
 * 权限：未登录 401、非 ADMIN 403。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdjustmentSyncFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");
    static final LocalDate EX1 = LocalDate.of(2026, 6, 10);
    static final LocalDate EX2 = LocalDate.of(2026, 7, 10);
    /** fuyao 推导因子：P=10, D=0.05, S=0.3 → ref=7.65 → factor=10/7.65。 */
    static final double FUYAO_FACTOR = 10.0 / 7.65;

    static final WireMockServer fuyao = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
    static final WireMockServer tickflow = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        fuyao.start();
        tickflow.start();
    }

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("adj-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.fuyao.base-url", fuyao::baseUrl);
        registry.add("app.data.tickflow.base-url", tickflow::baseUrl);
        // starter 档才有 adj_factor 限速能力（none/free 无复权因子，fail-closed）
        registry.add("app.data.tickflow.tier", () -> "starter");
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

    HttpClient admin;

    @BeforeAll
    void stubUpstreamsAndSeedKline() throws Exception {
        long ex1Ms = EX1.atStartOfDay(TRADE_ZONE).toInstant().toEpochMilli();
        long ex2Ms = EX2.atStartOfDay(TRADE_ZONE).toInstant().toEpochMilli();

        // fuyao 事件流：事件A（分红+送转）推导因子 10/7.65≈1.30719；事件B（无成分）因子 1.0
        fuyao.stubFor(get(urlPathEqualTo("/api/a-share/corporate-actions/adjustment-factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r1","data":{
                                  "thscode":"600519.SH","ticker":"600519","item":[
                                    {"ex_date_ms":%d,"dividend_per_share":0.05,"per_share_bonus":0.3},
                                    {"ex_date_ms":%d,"dividend_per_share":0.0,"per_share_bonus":0.0}]}}
                                """.formatted(ex1Ms, ex2Ms))));

        // TickFlow 因子：事件A 偏差 ~98bps（>10 告警）；事件B 偏差 0.5bps（阈值内静默）
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/ex_factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":{"600519.SH":[
                                  {"timestamp":%d,"adj_factor":1.32},
                                  {"timestamp":%d,"adj_factor":1.00005}]}}
                                """.formatted(ex1Ms, ex2Ms))));

        // 本地未复权日K：两事件的除权前收盘（10.0 / 7.65）
        new ParquetKlineRepository(dataDir.toAbsolutePath().toString()).upsert(List.of(
                new KlineRow("600519.SH", EX1.minusDays(1), 10.0, 10.0, 10.0, 10.0, 1.0, 1.0),
                new KlineRow("600519.SH", EX1, 7.6, 7.6, 7.6, 7.6, 1.0, 1.0),
                new KlineRow("600519.SH", EX2.minusDays(1), 7.65, 7.65, 7.65, 7.65, 1.0, 1.0),
                new KlineRow("600519.SH", EX2, 7.7, 7.7, 7.7, 7.7, 1.0, 1.0)));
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

    @Test
    @Order(1)
    void unauthenticatedRejected401() throws Exception {
        Resp resp = call(client(), "POST", "/api/data/adjustment/sync",
                "{\"symbols\":[\"600519.SH\"]}");
        assertThat(resp.status()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void nonAdminRejected403() throws Exception {
        admin = loginClient("adjadmin");
        HttpClient user = loginClient("adjuser");
        Resp resp = call(user, "POST", "/api/data/adjustment/sync",
                "{\"symbols\":[\"600519.SH\"]}");
        assertThat(resp.status()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void syncMergesDualSourcesAndAlertsOnExceededDiscrepancy() throws Exception {
        // fuyao key 走用户密钥（设置链）
        call(admin, "PUT", "/api/settings/secrets/fuyao", "{\"value\":\"fy-key\"}");

        Resp sync = call(admin, "POST", "/api/data/adjustment/sync",
                "{\"symbols\":[\"600519.SH\"]}");
        assertThat(sync.status()).isEqualTo(200);
        JsonNode data = sync.body().at("/data");
        assertThat(data.get("symbols").asInt()).isEqualTo(1);
        assertThat(data.get("mergedEvents").asInt()).isEqualTo(2);
        assertThat(data.get("factorsStored").asInt()).isEqualTo(2);
        assertThat(data.get("exceededCount").asInt()).isEqualTo(1);
        assertThat(data.get("withinCount").asInt()).isEqualTo(1);
        assertThat(data.get("thresholdBps").asInt()).isEqualTo(10);   // 注册表默认（V4 迁移）

        // 差异查询：超阈值（告警）与阈值内（静默）均可查来源
        Resp discrepancies = call(admin, "GET", "/api/data/adjustment/discrepancies", null);
        assertThat(discrepancies.status()).isEqualTo(200);
        JsonNode exceeded = discrepancies.body().at("/data/exceeded");
        assertThat(exceeded.size()).isEqualTo(1);
        assertThat(exceeded.get(0).get("discrepancy").get("symbol").asText()).isEqualTo("600519.SH");
        assertThat(exceeded.get(0).get("discrepancy").get("exDate").asText()).isEqualTo(EX1.toString());
        assertThat(exceeded.get(0).get("discrepancy").get("fuyaoFactor").asDouble())
                .isCloseTo(FUYAO_FACTOR, Offset.offset(1e-9));
        assertThat(exceeded.get(0).get("discrepancy").get("tickflowFactor").asDouble()).isEqualTo(1.32);
        JsonNode within = discrepancies.body().at("/data/within");
        assertThat(within.size()).isEqualTo(1);
        assertThat(within.get(0).get("discrepancy").get("exDate").asText()).isEqualTo(EX2.toString());

        // TSP 布局落盘：adj_factor/all.parquet，fuyao 因子（主基准）胜
        List<AdjustmentFactor> stored =
                new ParquetAdjFactorRepository(dataDir.toAbsolutePath().toString()).readAll();
        assertThat(stored).hasSize(2);
        assertThat(stored.get(0).tradeDate()).isEqualTo(EX1);
        assertThat(stored.get(0).exFactor()).isCloseTo(FUYAO_FACTOR,
                Offset.offset(1e-12));
        assertThat(stored.get(1).tradeDate()).isEqualTo(EX2);
        assertThat(stored.get(1).exFactor()).isEqualTo(1.0);
    }

    @Test
    @Order(4)
    void thresholdChangeTakesEffectImmediately() throws Exception {
        // AC4：config 覆盖（admin 用户层）→ 下一次同步即生效，无需重启
        Resp put = call(admin, "PUT", "/api/settings/user/market.adj-merge.threshold-bps",
                "{\"value\":\"5000\"}");
        assertThat(put.status()).isEqualTo(200);

        Resp sync = call(admin, "POST", "/api/data/adjustment/sync",
                "{\"symbols\":[\"600519.SH\"]}");
        assertThat(sync.status()).isEqualTo(200);
        assertThat(sync.body().at("/data/thresholdBps").asInt()).isEqualTo(5000);
        // 98bps 差异在 5000bps 阈值下转为静默
        assertThat(sync.body().at("/data/exceededCount").asInt()).isEqualTo(0);
        assertThat(sync.body().at("/data/withinCount").asInt()).isEqualTo(2);
    }

    record Resp(int status, JsonNode body) {
    }
}
