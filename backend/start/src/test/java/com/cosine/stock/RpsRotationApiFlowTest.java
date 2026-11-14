package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RPS-501 撤面 FlowTest：GET /api/rps/rotation（维度涨幅轮动矩阵）+
 * POST /api/rps/rotation-analyze（AI 维度轮动 NDJSON 流）。
 *
 * <ul>
 *   <li>无任何数据 → 200 诚实空形（dates/columns 空 + concept_count=0，
 *       上游 ext dimension not fetched yet 属正常态，不是 400）；</li>
 *   <li>kind 非法 / days 越界 → 400（上游 Query 校验语义）；</li>
 *   <li>rotation-analyze 无维度数据 → NDJSON 首行 type=error（本仓 AI 未配置
 *       门在前——错误事件语义同上游「永不 4xx」协议）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class RpsRotationApiFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            // 静态 @TempDir 注入晚于 DynamicPropertySource 求值（CI 实测 dataDir=null），
            // 与 KlineSyncRepairFlowTest 同法：Files.createTempDirectory 静态助手
            return Files.createTempDirectory("rps-rotation-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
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

    static final ObjectMapper JSON = new ObjectMapper();

    record Resp(int status, JsonNode body) {
    }

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    Resp call(HttpClient client, String method, String path) throws Exception {
        return call(client, method, path, null);
    }

    Resp call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(
                    jsonBody == null ? "{}" : jsonBody));
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(
                    jsonBody == null ? "{}" : jsonBody));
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
    void rotationHonestEmptyWithoutData() throws Exception {
        HttpClient user = loginClient("rpsuser");
        Resp resp = call(user, "GET", "/api/rps/rotation");
        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body().path("dates").isArray()).isTrue();
        assertThat(resp.body().path("dates").isEmpty()).isTrue();
        assertThat(resp.body().path("concept_count").asInt()).isZero();
    }

    @Test
    void invalidKindRejected400() throws Exception {
        HttpClient user = loginClient("rpsuser");
        Resp resp = call(user, "GET", "/api/rps/rotation?kind=bogus");
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body().path("message").asText()).contains("kind");
    }

    @Test
    void daysOutOfRangeRejected400() throws Exception {
        HttpClient user = loginClient("rpsuser");
        Resp resp = call(user, "GET", "/api/rps/rotation?days=5");
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body().path("message").asText()).contains("days");
    }

    @Test
    void analyzeWithoutDataYieldsNdjsonErrorEvent() throws Exception {
        HttpClient user = loginClient("rpsuser");
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/rps/rotation-analyze"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"days\":12,\"kind\":\"concept\"}"))
                .build();
        HttpResponse<InputStream> raw =
                user.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(raw.statusCode()).isEqualTo(200);
        // Content-Type 不强断言——ResponseBodyEmitter 流首字节前响应头可能未定（家族
        // 先例 AiAnalyzeFlowTest 同样只断言 NDJSON 事件本身）
        // 首个非 ping 行必为 type=error（AI 未配置门或无维度数据，二选一都是 error 终态）
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                raw.body(), StandardCharsets.UTF_8))) {
            String firstEvent = null;
            String line;
            while ((line = reader.readLine()) != null && firstEvent == null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode event = JSON.readTree(line);
                if ("ping".equals(event.path("type").asText())) {
                    continue;
                }
                firstEvent = line;
            }
            assertThat(firstEvent).isNotNull();
            assertThat(JSON.readTree(firstEvent).path("type").asText()).isEqualTo("error");
        }
    }
}
