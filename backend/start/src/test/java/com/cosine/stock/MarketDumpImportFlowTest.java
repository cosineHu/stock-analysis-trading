package com.cosine.stock;

import com.cosine.stock.domain.market.KlineRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.io.LocalOutputFile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票13）：全市场 dump 冷启动全链路。
 * WireMock 假 fuyao（签名端点 + S3 预签名下载，含过期 403 重签）→
 * ADMIN POST /api/data/dump/import → 轮询 progress 至 SUCCESS →
 * kline 端点抽样断言多标的历史；重跑 → 续传跳过、行数不变（幂等）。
 * 权限：未登录 401、非 ADMIN 403。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MarketDumpImportFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final ZoneId TRADE_ZONE = ZoneId.of("Asia/Shanghai");
    static final String SIGN_PATH = "/api/dump/market-dumps/daily-k/download-url";

    /** 契约 schema（endpoints-market-dumps.md 日K dump）。 */
    static final Schema DUMP_SCHEMA = new Schema.Parser().parse("""
            {"type":"record","name":"market_dump_daily_k","fields":[
              {"name":"thscode","type":"string"},
              {"name":"currency","type":"string"},
              {"name":"interval","type":"string"},
              {"name":"adjusted","type":"string"},
              {"name":"date_ms","type":"long"},
              {"name":"open_price","type":"double"},
              {"name":"high_price","type":"double"},
              {"name":"low_price","type":"double"},
              {"name":"close_price","type":"double"},
              {"name":"volume","type":["null","double"],"default":null},
              {"name":"turnover","type":["null","double"],"default":null}
            ]}""");

    static final WireMockServer fuyao = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        fuyao.start();
    }

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("dump-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.fuyao.base-url", fuyao::baseUrl);
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @TempDir
    static Path fixtureDir;

    @LocalServerPort
    int port;

    /** ADMIN 会话（首注册用户），Order(2) 建立后跨用例复用。 */
    HttpClient admin;

    @BeforeAll
    void stubFuyao() throws Exception {
        byte[] dumpBytes = dumpFixture();

        // 场景：第一次签名返回已过期 URL（403）→ 重签返回新 URL（200）
        fuyao.stubFor(get(urlPathEqualTo(SIGN_PATH))
                .inScenario("expired").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r1",
                                 "data":{"presigned_url":"%s/s3/expired.parquet?sig=old",
                                         "presigned_url_expires_at":"2026-01-01T00:00:01Z"}}
                                """.formatted(fuyao.baseUrl())))
                .willSetStateTo("resigned"));
        fuyao.stubFor(get(urlPathEqualTo(SIGN_PATH))
                .inScenario("expired").whenScenarioStateIs("resigned")
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r2",
                                 "data":{"presigned_url":"%s/s3/fresh-daily-k.parquet?sig=new",
                                         "presigned_url_expires_at":"2099-01-01T00:00:00Z"}}
                                """.formatted(fuyao.baseUrl()))));
        fuyao.stubFor(get(urlPathEqualTo("/s3/expired.parquet"))
                .willReturn(aResponse().withStatus(403).withBody("Request has expired")));
        fuyao.stubFor(get(urlPathEqualTo("/s3/fresh-daily-k.parquet"))
                .willReturn(aResponse().withBody(dumpBytes)));
    }

    /** 3 标的 × 3 交易日的小型 dump fixture（600519.SH 一天 volume/turnover null）。 */
    static byte[] dumpFixture() throws Exception {
        Path file = fixtureDir.resolve("daily-k.parquet");
        List<KlineRow> rows = List.of(
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 5), 1480.0, 1510.5, 1477.1, 1501.2, 5138300.0, 7.68e9),
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 6), 1490.0, 1515.0, 1485.0, 1505.0, null, null),
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 7), 1500.0, 1520.0, 1498.0, 1512.0, 6000000.0, 9.1e9),
                new KlineRow("000001.SZ", LocalDate.of(2026, 1, 5), 10.1, 10.5, 10.0, 10.4, 900000.0, 9.3e8),
                new KlineRow("000001.SZ", LocalDate.of(2026, 1, 6), 10.4, 10.6, 10.2, 10.5, 880000.0, 9.1e8),
                new KlineRow("300750.SZ", LocalDate.of(2026, 1, 7), 250.0, 255.0, 248.0, 253.0, 1.2e6, 3.0e8));
        try (var writer = AvroParquetWriter.<GenericRecord>builder(new LocalOutputFile(file))
                .withSchema(DUMP_SCHEMA)
                .config("parquet.avro.write-old-list-structure", "false")
                .build()) {
            for (KlineRow r : rows) {
                GenericRecord rec = new GenericData.Record(DUMP_SCHEMA);
                rec.put("thscode", r.symbol());
                rec.put("currency", "CNY");
                rec.put("interval", "1d");
                rec.put("adjusted", "none");
                rec.put("date_ms", r.date().atStartOfDay(TRADE_ZONE).toInstant().toEpochMilli());
                rec.put("open_price", r.open());
                rec.put("high_price", r.high());
                rec.put("low_price", r.low());
                rec.put("close_price", r.close());
                rec.put("volume", r.volume());
                rec.put("turnover", r.amount());
                writer.write(rec);
            }
        }
        return Files.readAllBytes(file);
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

    /** 注册并登录；首个注册用户为 ADMIN。 */
    HttpClient loginClient(String username) throws Exception {
        HttpClient c = client();
        call(c, "POST", "/api/auth/register",
                "{\"username\":\"%s\",\"password\":\"secret123\"}".formatted(username));
        Resp login = call(c, "POST", "/api/auth/login",
                "{\"username\":\"%s\",\"password\":\"secret123\"}".formatted(username));
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.body().at("/data/role").asText()).isEqualTo("ADMIN");
        return c;
    }

    /** 轮询进度至终态。 */
    JsonNode awaitTerminal(HttpClient admin) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            Resp resp = call(admin, "GET", "/api/data/dump/progress", null);
            assertThat(resp.status()).isEqualTo(200);
            last = resp.body().get("data");
            String status = last.get("status").asText();
            if (!"RUNNING".equals(status) && !"IDLE".equals(status)) {
                return last;
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("dump import did not finish in time: " + last);
    }

    JsonNode kline(HttpClient c, String symbol, int days) throws Exception {
        Resp resp = call(c, "GET", "/api/kline/daily?symbol=" + symbol + "&days=" + days, null);
        assertThat(resp.status()).isEqualTo(200);
        return resp.body();
    }

    record Resp(int status, JsonNode body) {
    }

    @Test
    @Order(1)
    void unauthenticatedRejected401() throws Exception {
        Resp resp = call(client(), "POST", "/api/data/dump/import", null);
        assertThat(resp.status()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void nonAdminRejected403() throws Exception {
        // 先注册 admin（首用户），再注册普通用户
        admin = loginClient("dumpadmin");
        HttpClient user = client();
        call(user, "POST", "/api/auth/register",
                "{\"username\":\"dumpuser\",\"password\":\"secret123\"}");
        Resp login = call(user, "POST", "/api/auth/login",
                "{\"username\":\"dumpuser\",\"password\":\"secret123\"}");
        assertThat(login.body().at("/data/role").asText()).isEqualTo("USER");

        Resp trigger = call(user, "POST", "/api/data/dump/import", null);
        assertThat(trigger.status()).isEqualTo(403);
        Resp progress = call(user, "GET", "/api/data/dump/progress", null);
        assertThat(progress.status()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void adminTriggerImportsWholeMarketHistoryQueryableViaKline() throws Exception {
        // API Key 走设置链（user_secrets fuyao）
        Resp secret = call(admin, "PUT", "/api/settings/secrets/fuyao",
                "{\"value\":\"fk-dump-test-key\"}");
        assertThat(secret.status()).isEqualTo(200);

        Resp trigger = call(admin, "POST", "/api/data/dump/import", null);
        assertThat(trigger.status()).isEqualTo(200);
        assertThat(trigger.body().at("/data/status").asText()).isIn("IDLE", "RUNNING", "SUCCESS");

        JsonNode finalProgress = awaitTerminal(admin);
        assertThat(finalProgress.get("status").asText()).isEqualTo("SUCCESS");
        assertThat(finalProgress.get("dump_type").asText()).isEqualTo("daily-k"); // 冷启动 → 全量
        assertThat(finalProgress.get("rows_processed").asLong()).isEqualTo(6);
        assertThat(finalProgress.get("failures")).isEmpty();

        // 过期 403 自动重签：签名端点两次 + 过期 URL 一次 + 新 URL 一次
        assertThat(fuyao.findAll(getRequestedFor(urlPathEqualTo(SIGN_PATH)))).hasSize(2);
        assertThat(fuyao.findAll(getRequestedFor(urlPathEqualTo("/s3/expired.parquet")))).hasSize(1);
        assertThat(fuyao.findAll(getRequestedFor(urlPathEqualTo("/s3/fresh-daily-k.parquet")))).hasSize(1);

        // 全市场历史可查：抽样断言若干标的
        JsonNode moutai = kline(admin, "600519.SH", 10);
        assertThat(moutai.get("rows")).hasSize(3);
        assertThat(moutai.get("rows").get(0).get("date").asText()).isEqualTo("2026-01-05");
        assertThat(moutai.get("rows").get(2).get("close").asDouble()).isEqualTo(1512.0);
        // null 未披露不补零
        assertThat(moutai.get("rows").get(1).has("volume")).isFalse();

        JsonNode pingan = kline(admin, "000001.SZ", 10);
        assertThat(pingan.get("rows")).hasSize(2);
        assertThat(pingan.get("rows").get(1).get("close").asDouble()).isEqualTo(10.5);

        JsonNode catl = kline(admin, "300750.SZ", 10);
        assertThat(catl.get("rows")).hasSize(1);
    }

    @Test
    @Order(4)
    void reRunSkipsCompletedDumpAndRowCountsUnchanged() throws Exception {
        Resp trigger = call(admin, "POST", "/api/data/dump/import", null);
        assertThat(trigger.status()).isEqualTo(200);
        JsonNode finalProgress = awaitTerminal(admin);

        // 续传：当日 daily-k 已完整导入 → 跳过，不重复下载/写库
        assertThat(finalProgress.get("status").asText()).isEqualTo("SUCCESS");
        assertThat(finalProgress.get("skipped").asBoolean()).isTrue();
        assertThat(finalProgress.get("rows_processed").asLong()).isEqualTo(0);

        // 行数不变（幂等）：抽样标的行数与首次导入一致
        JsonNode moutai = kline(admin, "600519.SH", 10);
        assertThat(moutai.get("rows")).hasSize(3);
        JsonNode pingan = kline(admin, "000001.SZ", 10);
        assertThat(pingan.get("rows")).hasSize(2);
    }
}
