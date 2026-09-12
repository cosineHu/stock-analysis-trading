package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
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
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 用户体系 v2（docs/user-system.md）：公共只读市场面 + 注册策略披露。
 *
 * <p>游客（零 cookie）视角：公共 GET 面 200（空库 zero-shape 亦然）；用户级面
 * 与写面 401（anyRequest.authenticated 语义不松动）；/api/auth/status 暴露
 * registration 策略供前端渲染注册入口。注册全链已由 AuthFlowTest 覆盖，此处
 * 只测策略披露与 CLOSED 拒绝（properties 覆盖）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = {"app.auth.registration-strategy=OPEN",
        "logging.level.org.springframework.security=DEBUG"})
class GuestPublicAccessFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    /** 零 cookie client = 游客（独立 cookie jar，天然无会话）。 */
    HttpClient guest() {
        CookieHandler.setDefault(new CookieManager());   // JDK 默认全局 handler 隔离
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    HttpResponse<String> get(HttpClient client, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void statusExposesRegistrationStrategyForUiEntry() throws Exception {
        HttpResponse<String> res = get(guest(), "/api/auth/status");
        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(res.body());
        assertThat(body.get("configured").asBoolean()).isFalse();
        assertThat(body.get("authenticated").asBoolean()).isFalse();
        assertThat(body.get("registration").asText()).isEqualTo("OPEN");
    }

    @Test
    void guestReadsPublicMarketSurfaceAnonymously() throws Exception {
        // 空库 zero-shape 亦须 200（口径与 OverviewMarketFlowTest 一致）；
        // heatmap/fund/events 为 fuyao 密钥链公共降级（resolveForPublic）回归位
        for (String path : new String[] {
                "/api/overview/market",
                "/api/knowledge/entries",
                "/api/ai/reports",
                "/api/regime/coverage",
                "/api/data/status",
                "/api/ext-data",
                "/api/heatmap/sectors?tag=industry",
                "/api/fund/profile?code=159915.SZ",
                "/api/events/calendar",
        }) {
            HttpResponse<String> res = get(guest(), path);
            assertThat(res.statusCode()).as("guest GET %s", path).isEqualTo(200);
        }
    }

    @Test
    void guestIsRejectedFromUserScopedAndWriteSurface() throws Exception {
        for (String path : new String[] {
                "/api/watchlist",
                "/api/settings",
                "/api/pipeline/jobs",
                "/api/monitor-rules",
        }) {
            HttpResponse<String> res = get(guest(), path);
            assertThat(res.statusCode()).as("guest GET %s", path).isEqualTo(401);
        }
        // 公共路径上的写面不放行（仅 GET 集 permitAll）
        HttpResponse<String> fetch = post(guest(), "/api/ext-data/presets/ext_gn_ths/fetch", "");
        assertThat(fetch.statusCode()).as("guest POST fetch").isEqualTo(401);
    }
}
