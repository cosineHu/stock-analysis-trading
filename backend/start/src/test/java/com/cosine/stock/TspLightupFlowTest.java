package com.cosine.stock;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;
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
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票19）：TSP vendored 前端点亮契约的 HTTP 端到端。
 * auth/status→setup（首用户引导=统一账号注册+会话）→ 单密码桥接 login {password}
 * → 启动关键 shim（settings/preferences/capabilities/data/version/quote-interval）
 * → K线 M1 增量（daily/latest、daily-batch、minute、minute-range、instruments）。
 * 未登录 401 / 密码错 401 / logout 会话失效均在同一链上验证。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TspLightupFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("tsp-lightup-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void dataDirProperty(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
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
    ParquetKlineRepository repository;

    @Autowired
    ParquetMinuteKlineRepository minuteRepository;

    @BeforeAll
    void seed() {
        repository.upsert(List.of(
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 5), 1480.0, 1510.5, 1477.1, 1501.2, 51383.0, 7.68e9),
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 6), 1490.0, 1515.0, 1485.0, 1505.0, null, null),
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 7), 1500.0, 1520.0, 1498.0, 1512.0, 60000.0, 9.1e9),
                new KlineRow("000001.SZ", LocalDate.of(2026, 1, 5), 10.1, 10.5, 10.0, 10.4, 900000.0, 9.3e8)));
        // 分钟K本地分区两个交易日（minute / minute-range 走本地，不触上游）
        List<MinuteKlineRow> minuteRows = new ArrayList<>();
        for (LocalDate date : List.of(LocalDate.of(2026, 1, 6), LocalDate.of(2026, 1, 7))) {
            for (int i = 0; i < 5; i++) {
                LocalDateTime t = date.atTime(9, 30 + i);
                minuteRows.add(new MinuteKlineRow("600519.SH", t, 1480.0 + i,
                        1481.0 + i, 1479.0 + i, 1480.5 + i, 1200.0 + i, 1.7e6 + i));
            }
        }
        minuteRepository.upsert(minuteRows);
    }

    // ---------------- HTTP helpers ----------------

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    record Resp(int status, JsonNode body) {
    }

    Resp call(HttpClient c, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = "POST".equals(method)
                ? builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody))
                : builder.GET();
        HttpResponse<String> raw = c.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(raw.statusCode(), raw.body() == null || raw.body().isEmpty()
                ? JSON.nullNode() : JSON.readTree(raw.body()));
    }

    // ---------------- 用例（顺序即操作路径） ----------------

    @Test
    @Order(1)
    void status_unconfigured_and_unauthenticated_before_bootstrap() throws Exception {
        Resp resp = call(client(), "GET", "/api/auth/status", null);
        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body().get("configured").asBoolean()).isFalse();
        assertThat(resp.body().get("authenticated").asBoolean()).isFalse();
    }

    @Test
    @Order(2)
    void protected_endpoint_rejects_anonymous_with_401() throws Exception {
        Resp resp = call(client(), "GET", "/api/kline/daily?symbol=600519.SH&days=5", null);
        assertThat(resp.status()).isEqualTo(401);
    }

    @Test
    @Order(3)
    void setup_registers_bridge_account_and_establishes_session() throws Exception {
        HttpClient c = client();
        Resp resp = call(c, "POST", "/api/auth/setup", "{\"password\":\"secret123\"}");
        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body().get("ok").asBoolean()).isTrue();

        Resp status = call(c, "GET", "/api/auth/status", null);
        assertThat(status.body().get("configured").asBoolean()).isTrue();
        assertThat(status.body().get("authenticated").asBoolean()).isTrue();
    }

    @Test
    @Order(4)
    void setup_twice_is_rejected() throws Exception {
        Resp resp = call(client(), "POST", "/api/auth/setup", "{\"password\":\"secret999\"}");
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    @Order(5)
    void boot_critical_shims_have_contract_shapes() throws Exception {
        HttpClient c = client();
        call(c, "POST", "/api/auth/login", "{\"password\":\"secret123\"}");

        Resp settings = call(c, "GET", "/api/settings", null);
        assertThat(settings.status()).isEqualTo(200);
        assertThat(settings.body().get("onboarding_completed").asBoolean()).isTrue();

        Resp prefs = call(c, "GET", "/api/settings/preferences", null);
        assertThat(prefs.status()).isEqualTo(200);
        assertThat(prefs.body().get("realtime_quotes_enabled").asBoolean()).isTrue();
        assertThat(prefs.body().has("sse_refresh_pages")).isTrue();
        assertThat(prefs.body().has("nav_order")).isTrue();

        Resp interval = call(c, "GET", "/api/settings/preferences/quote-interval", null);
        assertThat(interval.body().get("interval").asInt()).isPositive();
        assertThat(interval.body().get("max_interval").asInt()).isPositive();

        Resp caps = call(c, "GET", "/api/capabilities", null);
        assertThat(caps.body().get("label").asText()).isNotBlank();
        assertThat(caps.body().get("capabilities").isObject()).isTrue();

        Resp version = call(c, "GET", "/api/data/version", null);
        assertThat(version.body().get("version").asText()).isNotBlank();

        Resp health = call(c, "GET", "/health", null);
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.body().get("status").asText()).isEqualTo("ok");

        Resp minuteRefresh = call(c, "GET", "/api/settings/minute-refresh/status", null);
        assertThat(minuteRefresh.body().get("available").asBoolean()).isFalse();
    }

    @Test
    @Order(6)
    void kline_daily_latest_and_batch_shapes() throws Exception {
        HttpClient c = client();
        call(c, "POST", "/api/auth/login", "{\"password\":\"secret123\"}");

        Resp latest = call(c, "GET", "/api/kline/daily/latest?symbol=600519.SH", null);
        assertThat(latest.status()).isEqualTo(200);
        assertThat(latest.body().get("symbol").asText()).isEqualTo("600519.SH");
        assertThat(latest.body().get("source").asText()).isEqualTo("live");
        assertThat(latest.body().at("/row/close").asDouble()).isEqualTo(1512.0);

        Resp batch = call(c, "POST", "/api/kline/daily-batch",
                "{\"symbols\":[\"600519.SH\",\"000001.SZ\"],\"days\":5}");
        assertThat(batch.status()).isEqualTo(200);
        assertThat(batch.body().get("data").size()).isEqualTo(2);
        assertThat(batch.body().at("/data/600519.SH/0/date").asText()).isEqualTo("2026-01-05");
    }

    @Test
    @Order(7)
    void minute_single_and_range_read_local_partitions() throws Exception {
        HttpClient c = client();
        call(c, "POST", "/api/auth/login", "{\"password\":\"secret123\"}");

        Resp minute = call(c, "GET", "/api/kline/minute?symbol=600519.SH&date=2026-01-07", null);
        assertThat(minute.status()).isEqualTo(200);
        assertThat(minute.body().get("rows").size()).isEqualTo(5);
        assertThat(minute.body().get("source").asText()).isEqualTo("local");
        assertThat(minute.body().at("/rows/0/datetime").asText()).isEqualTo("2026-01-07 09:30");

        Resp range = call(c, "GET", "/api/kline/minute-range?symbol=600519.SH&days=10", null);
        assertThat(range.status()).isEqualTo(200);
        assertThat(range.body().get("source").asText()).isEqualTo("local");
        assertThat(range.body().get("sessions").size()).isEqualTo(2);
        assertThat(range.body().at("/sessions/0/date").asText()).isEqualTo("2026-01-06");

        Resp minuteBatch = call(c, "POST", "/api/kline/minute-batch",
                "{\"symbols\":[\"600519.SH\"],\"date\":\"2026-01-07\",\"prefer_local\":true}");
        assertThat(minute.status()).isEqualTo(200);
        assertThat(minuteBatch.body().get("full_minute_local").asBoolean()).isTrue();
        assertThat(minuteBatch.body().at("/data/600519.SH/0/close").asDouble()).isEqualTo(1480.5);
    }

    @Test
    @Order(8)
    void instrument_search_and_names_fall_back_to_symbol() throws Exception {
        HttpClient c = client();
        call(c, "POST", "/api/auth/login", "{\"password\":\"secret123\"}");

        Resp search = call(c, "GET", "/api/kline/instruments/search?q=600519&limit=20", null);
        assertThat(search.status()).isEqualTo(200);
        assertThat(search.body().at("/results/0/symbol").asText()).isEqualTo("600519.SH");
        assertThat(search.body().at("/results/0/name").asText()).isEqualTo("600519.SH");

        Resp names = call(c, "POST", "/api/kline/instruments/names", "[\"600519.SH\",\"999999.SH\"]");
        assertThat(names.status()).isEqualTo(200);
        assertThat(names.body().at("/names/600519.SH").asText()).isEqualTo("600519.SH");
        assertThat(names.body().at("/names/999999.SH").asText()).isEqualTo("999999.SH");
    }

    @Test
    @Order(9)
    void tsp_password_bridge_login_and_logout() throws Exception {
        // 独立无会话客户端：单密码形态 {password} 桥接 admin 账号
        HttpClient c = client();
        Resp bad = call(c, "POST", "/api/auth/login", "{\"password\":\"wrong-pass\"}");
        assertThat(bad.status()).isEqualTo(401);

        Resp ok = call(c, "POST", "/api/auth/login", "{\"password\":\"secret123\"}");
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.body().get("ok").asBoolean()).isTrue();

        Resp status = call(c, "GET", "/api/auth/status", null);
        assertThat(status.body().get("authenticated").asBoolean()).isTrue();

        // 会话生效：受保护端点可访问（工作台 COLA 形态 /api/auth/me 同链）
        Resp me = call(c, "GET", "/api/auth/me", null);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.body().at("/data/username").asText()).isEqualTo("admin");

        Resp logout = call(c, "POST", "/api/auth/logout", null);
        assertThat(logout.status()).isEqualTo(200);
        Resp after = call(c, "GET", "/api/auth/status", null);
        assertThat(after.body().get("authenticated").asBoolean()).isFalse();
    }

    @Test
    @Order(10)
    void error_bodies_carry_tsp_compatible_message_fields() throws Exception {
        Resp resp = call(client(), "POST", "/api/auth/setup", "{\"password\":\"x\"}");
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body().has("errCode")).isTrue();
        assertThat(resp.body().get("message").asText()).isNotBlank();
        assertThat(resp.body().get("detail").asText()).isNotBlank();
    }
}
