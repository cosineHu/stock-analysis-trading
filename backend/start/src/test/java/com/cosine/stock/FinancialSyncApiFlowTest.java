package com.cosine.stock;

import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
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
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * FIN-501 撤面 FlowTest：POST /api/financials/sync/{table} 真做——
 * <ul>
 *   <li>非法表名 400（上游 invalid table 同语义）；</li>
 *   <li>income 表同步：started=true → 后台虚拟线程经 WireMock 假扶摇拉取落盘 →
 *       轮询 /status 行数到位 → GET /income 回读 canonical 映射字段
 *       （operating_income→revenue、上海零点 ms→ISO 日期）；</li>
 *   <li>shares 表：扶摇无股本接口 → 诚实空转（started=true、无行、无远端请求）。</li>
 * </ul>
 * fuyao key 走用户密钥链（PUT /api/settings/secrets/fuyao，resolveForCurrentUser）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class FinancialSyncApiFlowTest {

    static final WireMockServer fuyao = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        fuyao.start();
    }

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            // 静态 @TempDir 注入晚于 DynamicPropertySource 求值（CI 实测 dataDir=null），
            // 与 KlineSyncRepairFlowTest 同法：Files.createTempDirectory 静态助手
            return Files.createTempDirectory("financial-sync-s1");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.fuyao.base-url", fuyao::baseUrl);
        registry.add("app.poll.trading-hours-gate", () -> "false");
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
    ParquetInstrumentsRepository instruments;

    static final ObjectMapper JSON = new ObjectMapper();

    record Resp(int status, JsonNode body) {
    }

    @BeforeAll
    void stubUpstreamsAndSeed() throws Exception {
        // 利润表 3 期（wire ms = 上海零点口径；canonical 字段映射断言在回读面）
        fuyao.stubFor(get(urlPathEqualTo("/api/a-share/financials/income-statements"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r1","data":{"item":[
                                  {"period_end_ms":1735574400000,"report_date_ms":1736784000000,
                                   "operating_income":150.5,"net_profit":80.25,"basic_eps":6.35},
                                  {"period_end_ms":1727740800000,"report_date_ms":1730304000000,
                                   "operating_income":140.0,"net_profit":75.0,"basic_eps":5.9},
                                  {"period_end_ms":1719763200000,"report_date_ms":1722278400000,
                                   "operating_income":130.0,"net_profit":70.0,"basic_eps":5.5}]}}
                                """)));
        // 标的全集：instruments 两行（universe 来源，上游 instruments.parquet 同位）
        instruments.upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "600519.SH", "贵州茅台", "600519", "SSE", "stock"),
                new ParquetInstrumentsRepository.InstrumentRow(
                        "000858.SZ", "五粮液", "000858", "SZSE", "stock")));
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
    void invalidTableRejected400() throws Exception {
        HttpClient user = loginClient("finuser");
        Resp resp = call(user, "POST", "/api/financials/sync/bogus", null);
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body().path("message").asText()).contains("invalid table");
    }

    @Test
    @Order(2)
    void incomeSyncLandsRowsReadableViaReadFace() throws Exception {
        HttpClient user = loginClient("finuser");
        // fuyao key 走用户密钥（设置链）
        call(user, "PUT", "/api/settings/secrets/fuyao", "{\"value\":\"fy-key\"}");

        Resp sync = call(user, "POST", "/api/financials/sync/income", null);
        assertThat(sync.status()).isEqualTo(200);
        assertThat(sync.body().path("status").asText()).isEqualTo("ok");
        assertThat(sync.body().path("synced").path("started").asBoolean()).isTrue();

        // 后台虚拟线程异步落盘：轮询 /status 至 income 行数到位
        Path part = dataDir.resolve("financials").resolve("income").resolve("part.parquet");
        for (int i = 0; i < 100 && !Files.exists(part); i++) {
            Thread.sleep(100);
        }
        assertThat(part).exists();
        Resp income = call(user, "GET", "/api/financials/income", null);
        assertThat(income.status()).isEqualTo(200);
        JsonNode data = income.body().path("data");
        assertThat(data.isArray()).isTrue();
        JsonNode first = StreamSupport.stream(data.spliterator(), false)
                .filter(r -> "600519.SH".equals(r.path("symbol").asText()))
                .findFirst().orElseThrow();
        assertThat(first.path("revenue").asDouble()).isEqualTo(150.5);
        assertThat(first.path("net_income").asDouble()).isEqualTo(80.25);
        assertThat(first.path("period_end").asText()).isEqualTo("2024-12-31");
        // 状态面：行数（2 标的 × 3 期）+ syncing 归位
        Resp status = call(user, "GET", "/api/financials/status", null);
        assertThat(status.body().path("available").asBoolean()).isTrue();
        assertThat(status.body().path("tables").path("income").path("rows").asInt()).isEqualTo(6);
        // symbols 口径 = 去重标的数（2），**不是 parquet 文件数（这里是 1 个
        // part.parquet）**。M115 实证：曾按文件数估计，真实部署 5553 标的读成 1；
        // 上游 _status 权威口径 df["symbol"].n_unique()。本断言锁死该语义——
        // 文件布局变化不该改变「覆盖了多少标的」的回答。
        assertThat(status.body().path("tables").path("income").path("symbols").asInt()).isEqualTo(2);
        assertThat(status.body().path("syncing").asBoolean()).isFalse();
    }

    @Test
    @Order(3)
    void sharesSyncIsHonestNoop() throws Exception {
        // 复用 finuser（Order(2) 已配 fuyao 密钥）——新用户无 key 会 fail-closed 成
        // started=false，那是另一条语义（无 key 拒面，单测已覆盖）
        HttpClient user = loginClient("finuser");
        Resp sync = call(user, "POST", "/api/financials/sync/shares", null);
        assertThat(sync.status()).isEqualTo(200);
        assertThat(sync.body().path("synced").path("started").asBoolean()).isTrue();
        // 扶摇无股本接口：不落任何行
        Resp income = call(user, "GET", "/api/financials/shares", null);
        assertThat(income.body().path("data").isEmpty()).isTrue();
        // 无远端请求（三报表/指标端点零命中之外的 shares 路径本就不存在——
        // income 端点命中计数只由 Order(2) 贡献）
        fuyao.verify(0, getRequestedFor(urlPathEqualTo("/api/a-share/financials/balance-sheets")));
        fuyao.verify(0, getRequestedFor(urlPathEqualTo("/api/a-share/financials/cash-flow-statements")));
    }
}
