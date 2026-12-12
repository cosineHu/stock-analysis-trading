package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M155 两件集成面：
 * <ol>
 *   <li><b>跨站写防护</b>（上游 255c2e5d4 的跨站拦截半边）：Sec-Fetch-Site:
 *       cross-site 的写方法 → 403 SEC-403——游客发起也得 403 而非 401，证明
 *       filter 先于安全链；无头/读方法不干预（cookie SameSite=Lax 兜底，
 *       {@code SessionCookieConfig} 显式化）；</li>
 *   <li><b>竞价评估窗偏好</b>（上游 839152899 同名契约）：GET 五键 + PUT 局部
 *       合并（HH:MM 归一）+ 非法时刻 400 fail-closed。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CrossSiteGuardAndAuctionWindowFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("crosssite-auction-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toString());
    }

    @LocalServerPort
    int port;

    HttpClient client;
    HttpClient bare;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "crosssite_probe");
        bare = HttpClient.newHttpClient();
    }

    /** 裸请求（自定义头面，Api.call 不带头）。 */
    private HttpResponse<String> raw(HttpClient c, String method, String path,
                                      String fetchSite, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        if (fetchSite != null) {
            builder.header("Sec-Fetch-Site", fetchSite);
        }
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            default -> throw new IllegalArgumentException(method);
        };
        return c.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void crossSiteWriteRejectedBeforeAuth() throws Exception {
        // 游客 + cross-site：若 filter 在安全链之后会先 401——403 证明先拦
        var resp = raw(bare, "POST", "/api/watchlist/groups", "cross-site", "{\"name\":\"x\"}");
        assertThat(resp.statusCode()).isEqualTo(403);
        assertThat(resp.body()).contains("SEC-403").contains("跨站");

        // 游客无头：正常落到认证语义（401，非 403）
        var plain = raw(bare, "POST", "/api/watchlist/groups", null, "{\"name\":\"x\"}");
        assertThat(plain.statusCode()).as("无头不干预——cookie SameSite 兜底").isEqualTo(401);

        // 跨站 GET（公共读面）不受影响
        var read = raw(bare, "GET", "/api/data/status", "cross-site", null);
        assertThat(read.statusCode()).as("读方法不拦").isEqualTo(200);
    }

    @Test
    void auctionStrategyWindowGetPutRoundTrip() throws Exception {
        // GET 五键契约（vendor api.ts auctionStrategyWindow 镜像）
        var get = Api.call(port, client, "GET", "/api/settings/preferences/auction-strategy-window");
        assertThat(get.get("status").asInt()).isEqualTo(200);
        assertThat(get.at("/body/enabled").isBoolean()).isTrue();
        assertThat(get.at("/body/start").asText()).matches("\\d{2}:\\d{2}:\\d{2}");
        assertThat(get.at("/body/end").asText()).matches("\\d{2}:\\d{2}:\\d{2}");
        assertThat(get.at("/body/default_start").asText()).isEqualTo("09:15:00");
        assertThat(get.at("/body/default_end").asText()).isEqualTo("09:30:00");

        // PUT 局部合并：HH:MM 归一、未提交键保持
        var put = Api.call(port, client, "PUT", "/api/settings/preferences/auction-strategy-window",
                "{\"start\":\"09:26\"}");
        assertThat(put.get("status").asInt()).isEqualTo(200);
        assertThat(put.at("/body/start").asText()).isEqualTo("09:26:00");
        var reread = Api.call(port, client, "GET", "/api/settings/preferences/auction-strategy-window");
        assertThat(reread.at("/body/start").asText()).isEqualTo("09:26:00");
        assertThat(reread.at("/body/end").asText()).isEqualTo("09:30:00");   // 未提交键不被冲

        // 非法时刻 fail-closed 400（PREF-002），存储不留半截
        var bad = Api.call(port, client, "PUT", "/api/settings/preferences/auction-strategy-window",
                "{\"start\":\"25:99\"}");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        assertThat(bad.at("/body/errCode").asText()).isEqualTo("PREF-002");
        var after = Api.call(port, client, "GET", "/api/settings/preferences/auction-strategy-window");
        assertThat(after.at("/body/start").asText()).isEqualTo("09:26:00");
    }
}
