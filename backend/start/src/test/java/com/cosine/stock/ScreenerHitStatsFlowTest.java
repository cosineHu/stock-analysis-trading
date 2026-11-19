package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M16-P3 选股命中回灌统计契约（V41 screener_hit_evals）。
 *
 * <p>覆盖面：空态（无结算记录 → 空表 + 免责行在位）/ 跨用户隔离 / settle 端点的
 * 幂等重跑 / 统计行键集 snake_case / 未结算过 = null。
 *
 * <p>不覆盖真实结算的行情计算（需 enriched 分区 + 指数分区 fixture，改由域/装配
 * 单测锁定口径，见 {@code ScreenerHitEvalRepository} 与 GUI 活体验证）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScreenerHitStatsFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) throws Exception {
        Path dir = Files.createTempDirectory("m16-hit-stats-");
        registry.add("app.data.dir", () -> dir.toAbsolutePath().toString());
    }

    @LocalServerPort
    int port;

    HttpClient owner;
    HttpClient stranger;
    long ownerId;

    @Autowired
    JdbcTemplate jdbc;

    record Resp(int status, JsonNode body) {
    }

    HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    }

    Resp call(HttpClient client, String method, String path) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path));
        builder = switch (method) {
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.noBody());
            default -> builder.GET();
        };
        HttpResponse<String> raw = client.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        return new Resp(raw.statusCode(), raw.body() == null || raw.body().isEmpty()
                ? null : JSON.readTree(raw.body()));
    }

    HttpClient registerAndLogin(String username) throws Exception {
        HttpClient c = client();
        for (String endpoint : List.of("/api/auth/register", "/api/auth/login")) {
            HttpResponse<String> res = c.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + endpoint))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"username\":\"%s\",\"password\":\"secret123\"}"
                                            .formatted(username)))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).isEqualTo(200);
        }
        return c;
    }

    long userIdOf(String username) {
        return jdbc.queryForObject("SELECT id FROM users WHERE username = ?",
                Long.class, username);
    }

    /** 直插一条已结算行（统计读面用；绕过行情计算）。 */
    void insertDone(long userId, String strategyKey, LocalDate asOf, String symbol,
                    int horizon, double retPct, Boolean hit, Double excessPct) {
        String eval = "{\"close\":10.5,\"ret_pct\":" + retPct
                + (hit == null ? "" : ",\"hit\":" + hit)
                + (excessPct == null ? "" : ",\"excess_pct\":" + excessPct) + "}";
        jdbc.update("""
                INSERT INTO screener_hit_evals
                    (user_id, strategy_key, as_of, symbol, horizon, base_close,
                     eval_status, eval, settled_at)
                VALUES (?, ?, ?, ?, ?, 10.0, 'done', ?::jsonb, now())
                ON CONFLICT (user_id, strategy_key, as_of, symbol, horizon) DO NOTHING
                """, userId, strategyKey, java.sql.Date.valueOf(asOf), symbol, horizon, eval);
    }

    @BeforeAll
    void setUp() throws Exception {
        owner = registerAndLogin("m16hitowner");
        stranger = registerAndLogin("m16hitstranger");
        ownerId = userIdOf("m16hitowner");
    }

    @Test
    @Order(1)
    void emptyStateReturnsEmptyStatsWithDisclaimer() throws Exception {
        Resp res = call(owner, "GET", "/api/screener/hit-stats");
        assertThat(res.status()).as("body=" + res.body()).isEqualTo(200);
        assertThat(res.body().get("stats").isArray()).isTrue();
        assertThat(res.body().get("stats").size()).isZero();
        assertThat(res.body().get("horizons").toString()).isEqualTo("[1,3,5,10]");
        assertThat(res.body().get("disclaimer").asText()).contains("不构成策略优劣评价");
        assertThat(res.body().get("latest_settled_at").isNull()).isTrue();
    }

    @Test
    @Order(2)
    void unauthenticatedIsRejected() throws Exception {
        Resp res = call(client(), "GET", "/api/screener/hit-stats");
        assertThat(res.status()).isEqualTo(401);
    }

    @Test
    @Order(3)
    void statsAggregatesPerStrategyAndHorizon() throws Exception {
        LocalDate day = LocalDate.parse("2026-06-01");
        insertDone(ownerId, "ma_cross", day, "600519.SH", 5, 3.2, true, 1.1);
        insertDone(ownerId, "ma_cross", day, "000001.SZ", 5, -1.4, false, -0.6);
        insertDone(ownerId, "ma_cross", day, "600036.SH", 5, 0.8, true, null);
        Resp res = call(owner, "GET", "/api/screener/hit-stats?strategy_id=ma_cross");
        assertThat(res.status()).isEqualTo(200);
        JsonNode stats = res.body().get("stats");
        assertThat(stats.size()).isEqualTo(1);
        JsonNode row = stats.get(0);
        assertThat(row.get("strategy_key").asText()).isEqualTo("ma_cross");
        assertThat(row.get("horizon").asInt()).isEqualTo(5);
        assertThat(row.get("n").asLong()).isEqualTo(3);
        assertThat(row.get("hits").asLong()).isEqualTo(2);
        assertThat(row.get("misses").asLong()).isEqualTo(1);
        assertThat(row.get("hit_rate").asDouble()).isCloseTo(0.6667,
                org.assertj.core.data.Offset.offset(0.0002));
        // avg_excess_pct 只对非 null 求均值（1.1 与 -0.6 → 0.25）
        assertThat(row.get("avg_excess_pct").asDouble()).isCloseTo(0.25,
                org.assertj.core.data.Offset.offset(0.0002));
        assertThat(res.body().get("latest_settled_at").isNull()).isFalse();
    }

    @Test
    @Order(4)
    void crossUserIsolationHidesOtherRows() throws Exception {
        Resp res = call(stranger, "GET", "/api/screener/hit-stats");
        assertThat(res.status()).isEqualTo(200);
        assertThat(res.body().get("stats").size()).isZero();
    }

    @Test
    @Order(5)
    void settleEndpointIsIdempotentWithoutRuns() throws Exception {
        // 无 screener_runs + 无 enriched 分区：seed/settle 都应为 0 且不报错
        Resp first = call(owner, "POST", "/api/screener/hit-stats/settle");
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.body().get("seeded").asInt()).isZero();
        assertThat(first.body().get("settled").asInt()).isZero();
        Resp second = call(owner, "POST", "/api/screener/hit-stats/settle");
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.body().get("seeded").asInt()).isZero();
    }

    @Test
    @Order(6)
    void noBaseRowsAreTerminalAndNotCounted() throws Exception {
        // no_base 行不进统计（COUNT 只取 done）
        jdbc.update("""
                INSERT INTO screener_hit_evals
                    (user_id, strategy_key, as_of, symbol, horizon, base_close, eval_status)
                VALUES (?, 'no_base_case', DATE '2026-06-02', '688111.SH', 1, NULL, 'no_base')
                ON CONFLICT DO NOTHING
                """, ownerId);
        Resp res = call(owner, "GET", "/api/screener/hit-stats?strategy_id=no_base_case");
        assertThat(res.status()).isEqualTo(200);
        assertThat(res.body().get("stats").size()).isZero();
    }
}
