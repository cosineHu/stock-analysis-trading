package com.cosine.stock;

import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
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
 * S1（票15）：盘前盘后管道全链路。
 * WireMock 假 TickFlow（日K批量 + ex_factors）+ 假 fuyao（corporate-actions 空）→
 * ADMIN POST /api/data/pipeline/post-market/rerun（forced 默认）→ job SUCCEEDED →
 * 日K落盘 → 质量快照（缺失率 0 / 异常值 1：600519 日2 +12% > 主板 10%+1%）→
 * GET /api/data/quality/latest 可查 → forced=false 二次触发被幂等键跳过 →
 * forced=true 可强制重跑 → GET /api/data/pipeline/jobs 历史（状态/耗时/错误摘要）。
 * 权限：未登录 401、非 ADMIN 403。管道调度器经 app.pipeline.enabled=false 关闭
 * （窗口触发的幂等路径由 forced=false 端点同一入口验证）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PipelineFlowTest {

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
            dataDir = Files.createTempDirectory("pipeline-s1-data");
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
        registry.add("app.pipeline.enabled", () -> "false");   // 窗口调度关闭：幂等路径经 forced=false 验证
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
    void stubUpstreams() {
        long day1Ms = DAY1.atStartOfDay(CN).toInstant().toEpochMilli();
        long day2Ms = DAY2.atStartOfDay(CN).toInstant().toEpochMilli();

        // TickFlow 日K：600519 日2 +12%（> 主板 10%+1% 容差 → 异常值 1 条）；000001 正常
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":{
                                  "600519.SH":{"timestamp":[%d,%d],
                                    "open":[10.0,11.0],"high":[10.1,11.3],"low":[9.9,10.9],
                                    "close":[10.0,11.2],"volume":[100.0,120.0],"amount":[1000.0,1300.0]},
                                  "000001.SZ":{"timestamp":[%d,%d],
                                    "open":[10.0,10.05],"high":[10.1,10.2],"low":[9.9,10.0],
                                    "close":[10.0,10.1],"volume":[100.0,110.0],"amount":[1000.0,1100.0]}}}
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

    @Autowired
    JdbcTemplate jdbc;

    /**
     * 固定钟装配（M14-P4）：幂等键 = job_name + LocalDate.now(clock)（真实时钟
     * 时跨午夜跑必红——Order(3) 写入的 SUCCEEDED 属「昨天」，Order(4) 用「今天」
     * claim 不命中即真 rerun）。产品侧 clock 本就可注入（SecurityBeans 注释明示
     * 可测设计），这里 @Primary 覆盖为固定值；与 DAY2 同日的北京午时，远离日界。
     */
    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(Instant.parse("2026-09-04T06:00:00Z"), ZoneId.of("UTC"));
        }
    }

    long sourceIdByName(String name) {
        return jdbc.queryForObject(
                "SELECT id FROM user_data_sources WHERE name = ?", Long.class, name);
    }

    @Test
    @Order(1)
    void unauthenticatedRejected401() throws Exception {
        Resp resp = call(client(), "POST", "/api/data/pipeline/post-market/rerun", null);
        assertThat(resp.status()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void nonAdminRejected403() throws Exception {
        admin = loginClient("pipeadmin");   // 首个注册用户自动 ADMIN
        HttpClient user = loginClient("pipeuser");
        Resp resp = call(user, "POST", "/api/data/pipeline/post-market/rerun", null);
        assertThat(resp.status()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void postMarketRerunSucceedsAndQualityIsQueryable() throws Exception {
        // 复权同步在管道上下文走全局键链（票18 §9.7-C）：把 fuyao key 捐入系统池
        Resp createSource = call(admin, "POST", "/api/settings/datasources",
                "{\"name\":\"fy-pool\",\"provider\":\"fuyao\",\"tier\":\"standard\",\"apiKey\":\"fy-key\"}");
        assertThat(createSource.status()).isEqualTo(200);
        Resp donate = call(admin, "POST", "/api/settings/datasources/"
                + sourceIdByName("fy-pool") + "/donate", null);
        assertThat(donate.status()).isEqualTo(200);
        Resp rerun = call(admin, "POST", "/api/data/pipeline/post-market/rerun", null);
        assertThat(rerun.status()).isEqualTo(200);
        JsonNode result = rerun.body().at("/data");
        assertThat(result.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(result.get("skipped").asBoolean()).isFalse();
        assertThat(result.get("durationMs").asLong()).isGreaterThanOrEqualTo(0);

        // 日K 落盘（管道步骤 1）
        var klineRepo = new ParquetKlineRepository(
                dataDir.toAbsolutePath().toString());
        assertThat(klineRepo.latestPartitionDate()).isEqualTo(DAY2);
        assertThat(klineRepo.readPartitionAll(DAY2)).hasSize(2);

        // enriched 15 列落盘（管道步骤 3，票 M2-04）：同日两标的均有 enriched 行
        var enrichedRepo = new ParquetEnrichedRepository(
                dataDir.toAbsolutePath().toString());
        assertThat(enrichedRepo.latestPartitionDate()).isEqualTo(DAY2);
        assertThat(enrichedRepo.readPartitionAll(DAY2)).hasSize(2);
        // 无复权因子：adjusted == raw；未接线列 null。
        // 600519 日2 +12% 触主板涨停 → consecutive_limit_ups=1（与质量校验异常值同源）；
        // 000001 +1% 未触板 → 0
        assertThat(enrichedRepo.readPartitionAll(DAY2)).allSatisfy(r -> {
            assertThat(r.close()).isEqualTo(r.rawClose());
            assertThat(r.turnoverRate()).isNull();
            assertThat(r.quoteTs()).isNull();
        });
        assertThat(enrichedRepo.readDaily("600519.SH", 1).get(0).consecutiveLimitUps()).isEqualTo(1);
        assertThat(enrichedRepo.readDaily("000001.SZ", 1).get(0).consecutiveLimitUps()).isZero();

        // 质量指标可查询（管道步骤 4）：缺失率 0、异常值 1（600519 +12%）、差异率 0
        Resp quality = call(admin, "GET", "/api/data/quality/latest", null);
        assertThat(quality.status()).isEqualTo(200);
        JsonNode snapshot = quality.body().at("/data");
        assertThat(snapshot.get("missingRateBps").asInt()).isZero();
        assertThat(snapshot.get("dualDiffRateBps").asInt()).isZero();
        assertThat(snapshot.get("anomalyCount").asInt()).isEqualTo(1);
        assertThat(snapshot.get("details").toString()).contains("600519.SH");

        // job 历史可查（任务名/交易日/状态/耗时/错误摘要）
        Resp jobs = call(admin, "GET", "/api/data/pipeline/jobs?limit=20", null);
        assertThat(jobs.status()).isEqualTo(200);
        JsonNode history = jobs.body().at("/data");
        assertThat(history.size()).isGreaterThanOrEqualTo(1);
        assertThat(history.get(0).get("jobName").asText()).isEqualTo("post-market");
        assertThat(history.get(0).get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(history.get(0).has("durationMs")).isTrue();
        assertThat(history.get(0).has("errorSummary")).isTrue();
    }

    @Test
    @Order(4)
    void nonForcedTriggerIsSkippedByIdempotencyKey() throws Exception {
        // 同一交易日同任务：非强制路径（调度器同一入口）被幂等键拒绝
        Resp rerun = call(admin, "POST", "/api/data/pipeline/post-market/rerun?forced=false", null);
        assertThat(rerun.status()).isEqualTo(200);
        JsonNode result = rerun.body().at("/data");
        assertThat(result.get("skipped").asBoolean()).isTrue();
        assertThat(result.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(result.get("durationMs").isNull()).isTrue();
    }

    @Test
    @Order(5)
    void forcedRerunResetsSucceededJob() throws Exception {
        Resp rerun = call(admin, "POST", "/api/data/pipeline/post-market/rerun?forced=true", null);
        assertThat(rerun.status()).isEqualTo(200);
        JsonNode result = rerun.body().at("/data");
        assertThat(result.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(result.get("skipped").asBoolean()).isFalse();

        // 强制重跑后质量快照被覆盖（同日一行）
        Resp quality = call(admin, "GET", "/api/data/quality/latest", null);
        assertThat(quality.body().at("/data/anomalyCount").asInt()).isEqualTo(1);
    }

    @Test
    @Order(6)
    void unknownPipelineNameRejected() throws Exception {
        Resp resp = call(admin, "POST", "/api/data/pipeline/no-such/rerun", null);
        assertThat(resp.status()).isGreaterThanOrEqualTo(400);   // BizException PIPE-001
    }

    record Resp(int status, JsonNode body) {
    }
}
