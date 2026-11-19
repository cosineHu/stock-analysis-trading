package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;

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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M14-P2 运行历史端点契约（V40 backtest_runs 读面；写侧由 BacktestJobExe
 * 终态回调承载，活体验收走真回测）：jdbc 直插两行留痕（SUCCEEDED 带 metrics +
 * FAILED）→ 断言列表倒序逐键 snake_case / 详情键集 / 跨用户 404 / 参数校验。
 * 不发真回测（面板数据重）——读面与写面解耦，写面在 BacktestPage GUI 活体验证。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BacktestRunsFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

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
    long adminUserId;
    HttpClient other;
    long otherUserId;

    @Autowired
    JdbcTemplate jdbc;

    record Resp(int status, JsonNode body) {
    }

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .build();
    }

    Resp call(HttpClient client, String method, String path) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        builder = switch (method) {
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.noBody());
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.noBody());
            default -> builder.GET();
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(raw.statusCode(), raw.body() == null || raw.body().isEmpty()
                ? null : JSON.readTree(raw.body()));
    }

    HttpClient registerAndLogin(String username) throws Exception {
        HttpClient c = client();
        HttpResponse<String> reg = c.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/auth/register"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"username\":\"%s\",\"password\":\"secret123\"}".formatted(username)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(reg.statusCode()).isEqualTo(200);
        HttpResponse<String> login = c.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"username\":\"%s\",\"password\":\"secret123\"}".formatted(username)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).isEqualTo(200);
        return c;
    }

    long userIdOf(String username) {
        return jdbc.queryForObject("SELECT id FROM users WHERE username = ?", Long.class, username);
    }

    void insertRun(long userId, String runKey, String strategyId, String status,
                   String metricsJson, String errorSummary) {
        jdbc.update("""
                INSERT INTO backtest_runs (run_key, user_id, request_json, strategy_id,
                                           start_date, end_date, status, error_summary,
                                           duration_ms, metrics_json)
                VALUES (?, ?, ?::jsonb, ?, DATE '2026-05-01', DATE '2026-10-31', ?, ?, 12345, ?::jsonb)
                """, runKey, userId,
                "{\"strategy_id\":\"" + strategyId + "\",\"start\":\"2026-05-01\"}",
                strategyId, status, errorSummary, metricsJson);
    }

    @BeforeAll
    void setUp() throws Exception {
        admin = registerAndLogin("m14admin");
        other = registerAndLogin("m14other");
        adminUserId = userIdOf("m14admin");
        otherUserId = userIdOf("m14other");
        // 两行 admin 留痕：新行（带 metrics）+ 旧行（FAILED）；other 一行（隔离面）
        insertRun(adminUserId, "key_new", "ma_cross", "SUCCEEDED",
                "{\"total_return\":0.234,\"max_drawdown\":-0.081,\"sharpe\":1.42,\"n_trades\":17}",
                null);
        insertRun(adminUserId, "key_old", "dual_ma", "FAILED", null, "数据面不可用");
        insertRun(otherUserId, "key_other", "ma_cross", "SUCCEEDED",
                "{\"total_return\":0.5}", null);
        // 同批插入 created_at 同值——旧行显式回退，让列表「新在前」语义真实可断言
        jdbc.update("UPDATE backtest_runs SET created_at = now() - INTERVAL '1 hour' WHERE run_key = ?",
                "key_old");
    }

    @Test
    @Order(1)
    void unauthenticatedRejected401() throws Exception {
        assertThat(call(client(), "GET", "/api/backtest/runs").status()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void listReturnsOwnRunsNewestFirstWithSnakeCaseKeys() throws Exception {
        Resp resp = call(admin, "GET", "/api/backtest/runs");
        assertThat(resp.status()).isEqualTo(200);
        JsonNode runs = resp.body().get("runs");
        assertThat(runs.size()).isEqualTo(2);
        // 倒序（新在前——直插时同 created_at 默认值，按 id DESC 稳定）
        assertThat(runs.get(0).get("run_key").asText()).isEqualTo("key_new");
        JsonNode first = runs.get(0);
        // 契约键逐键（snake_case 纪律）
        assertThat(first.has("run_key")).isTrue();
        assertThat(first.has("strategy_id")).isTrue();
        assertThat(first.has("status")).isTrue();
        assertThat(first.has("start_date")).isTrue();
        assertThat(first.has("end_date")).isTrue();
        assertThat(first.has("duration_ms")).isTrue();
        assertThat(first.has("created_at")).isTrue();
        assertThat(first.has("data_stale")).isTrue();
        assertThat(first.has("total_return")).isTrue();
        assertThat(first.has("max_drawdown")).isTrue();
        assertThat(first.has("sharpe")).isTrue();
        assertThat(first.has("n_trades")).isTrue();
        // metrics 头三键直通
        assertThat(first.get("total_return").asDouble()).isEqualTo(0.234);
        assertThat(first.get("max_drawdown").asDouble()).isEqualTo(-0.081);
        assertThat(first.get("sharpe").asDouble()).isEqualTo(1.42);
        assertThat(first.get("n_trades").asInt()).isEqualTo(17);
        // FAILED 行指标如实 null
        JsonNode failed = runs.get(1);
        assertThat(failed.get("status").asText()).isEqualTo("FAILED");
        assertThat(failed.get("total_return").isNull()).isTrue();
    }

    @Test
    @Order(3)
    void detailExposesFullShapeAndDisclaimer() throws Exception {
        Resp resp = call(admin, "GET", "/api/backtest/runs/key_new");
        assertThat(resp.status()).isEqualTo(200);
        JsonNode d = resp.body();
        assertThat(d.get("run_key").asText()).isEqualTo("key_new");
        assertThat(d.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(d.get("error_summary").isNull()).isTrue();
        assertThat(d.get("start_date").asText()).isEqualTo("2026-05-01");
        assertThat(d.get("end_date").asText()).isEqualTo("2026-10-31");
        assertThat(d.get("duration_ms").asLong()).isEqualTo(12345L);
        assertThat(d.get("data_stale").isBoolean()).isTrue();
        assertThat(d.get("disclaimer").asText()).contains("不构成投资建议");
        // request/metrics 为 jsonb 投影（对象形状）
        assertThat(d.get("request").get("strategy_id").asText()).isEqualTo("ma_cross");
        assertThat(d.get("metrics").get("sharpe").asDouble()).isEqualTo(1.42);
    }

    @Test
    @Order(4)
    void crossUserRunKeyIs404() throws Exception {
        assertThat(call(other, "GET", "/api/backtest/runs/key_new").status()).isEqualTo(404);
        assertThat(call(admin, "GET", "/api/backtest/runs/key_other").status()).isEqualTo(404);
        assertThat(call(admin, "GET", "/api/backtest/runs/key_missing").status()).isEqualTo(404);
    }

    @Test
    @Order(5)
    void invalidParamsRejected400() throws Exception {
        assertThat(call(admin, "GET", "/api/backtest/runs?limit=0").status()).isEqualTo(400);
        assertThat(call(admin, "GET", "/api/backtest/runs?limit=1000").status()).isEqualTo(400);
        assertThat(call(admin, "GET", "/api/backtest/runs?status=NOPE").status()).isEqualTo(400);
    }

    @Test
    @Order(6)
    void timestampRoundTripIsEpochMillis() throws Exception {
        // created_at 由 jdbc 默认 now() 写入；读回 epoch millis 形状
        Timestamp dbTs = jdbc.queryForObject(
                "SELECT created_at FROM backtest_runs WHERE run_key = ?", Timestamp.class, "key_new");
        Resp resp = call(admin, "GET", "/api/backtest/runs/key_new");
        long apiTs = resp.body().get("created_at").asLong();
        assertThat(apiTs).isEqualTo(dbTs.toInstant().toEpochMilli());
        // 与 Instant 换算的守门（防止时区偏移静默漂移）
        Instant.ofEpochMilli(apiTs);
    }
}
