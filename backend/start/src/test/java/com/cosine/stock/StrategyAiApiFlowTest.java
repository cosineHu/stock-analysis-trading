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
import java.util.ArrayList;
import java.util.List;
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
 * STRATEGY-501 信号级真做 FlowTest（AI 未配置形态——错误语义面验证）：
 * <ul>
 *   <li>POST /api/strategies/ai/test → 200 {@code {ok:false, error_type:NotConfigured}}
 *       （ok:false 是正常返回不是异常——上游同语义）；</li>
 *   <li>POST /api/custom-signals/ai/generate：空描述 400（SIGNAL-AI-002，先于 AI
 *       配置闸）；有描述但 AI 未配置 400（AI-001）——原 SIGNAL-AI-001 全拒撤除；</li>
 *   <li>POST /api/strategies/build：AI 未配置 400（AI-001）——原 STRATEGY-501 全拒撤除；
 *       无效 step 400（STRATEGY-002）；</li>
 *   <li>POST /api/strategies/build/stream → 200 NDJSON：meta 事件先发（上游同序）、
 *       随后 error 事件（AI-001），error 终态无 result。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class StrategyAiApiFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            // 静态 @TempDir 注入晚于 DynamicPropertySource 求值（CI 实测 dataDir=null），
            // 与 KlineSyncRepairFlowTest 同法：Files.createTempDirectory 静态助手
            return Files.createTempDirectory("strategy-ai-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.poll.trading-hours-gate", () -> "false");
        // AI 面全部指向不可达端点 = isConfigured=false（fail-closed 语义验证）
        registry.add("AI_API_KEY", () -> "");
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
    void aiTestReturnsOkFalseWhenUnconfigured() throws Exception {
        HttpClient user = loginClient("straiuser");
        Resp resp = call(user, "POST", "/api/strategies/ai/test", "{}");
        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body().path("ok").asBoolean()).isFalse();
        assertThat(resp.body().path("error_type").asText()).isEqualTo("NotConfigured");
        assertThat(resp.body().path("error").asText()).isNotBlank();
    }

    @Test
    void signalGenerateBlankDescriptionRejected400() throws Exception {
        HttpClient user = loginClient("straiuser");
        Resp resp = call(user, "POST", "/api/custom-signals/ai/generate",
                "{\"description\":\"   \"}");
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body().path("message").asText()).contains("描述");
    }

    @Test
    void signalGenerateUnconfiguredRejected400() throws Exception {
        HttpClient user = loginClient("straiuser");
        Resp resp = call(user, "POST", "/api/custom-signals/ai/generate",
                "{\"description\":\"放量上涨且换手率超过5%\"}");
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body().path("message").asText()).contains("AI");
    }

    @Test
    void buildUnconfiguredRejected400NotStrategyReject() throws Exception {
        HttpClient user = loginClient("straiuser");
        Resp resp = call(user, "POST", "/api/strategies/build",
                "{\"step\":1,\"name\":\"测试\",\"description\":\"d\",\"rules\":\"r\"}");
        assertThat(resp.status()).isEqualTo(400);
        // 原 STRATEGY-501 全拒已撤：现走 AI 配置闸（fail-closed 语义）
        assertThat(resp.body().path("message").asText()).contains("AI");
    }

    @Test
    void buildInvalidStepRejected400() throws Exception {
        HttpClient user = loginClient("straiuser");
        Resp resp = call(user, "POST", "/api/strategies/build",
                "{\"step\":3}");
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body().path("message").asText()).contains("步骤");
    }

    // ── ai/iterate 真做（checkpoint §二十三，撤 STRATEGY-501 迭代半边）──

    @Test
    void iterateInvalidRoundsRejected400BeforeAiGate() throws Exception {
        HttpClient user = loginClient("straiuser");
        Resp resp = call(user, "POST", "/api/strategies/ai/iterate",
                "{\"max_rounds\":0}");
        assertThat(resp.status()).isEqualTo(400);
        // 参数闸先于 AI 配置闸（编排层第一道校验）
        assertThat(resp.body().path("message").asText()).contains("轮次");
    }

    @Test
    void iterateUnconfiguredRejected400AiGateNotStrategyReject() throws Exception {
        HttpClient user = loginClient("straiuser");
        Resp resp = call(user, "POST", "/api/strategies/ai/iterate",
                "{\"name\":\"测试\",\"description\":\"放量上涨\",\"max_rounds\":2}");
        assertThat(resp.status()).isEqualTo(400);
        // 原 STRATEGY-501 迭代拒面已撤：验证步有 csg_ 求值面（§二十一），
        // 未配 AI 时走配置闸（fail-closed），不是策略域拒
        assertThat(resp.body().path("message").asText()).contains("AI");
    }

    @Test
    void buildStreamYieldsMetaThenErrorNdjson() throws Exception {
        HttpClient user = loginClient("straiuser");
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/strategies/build/stream"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"step\":1,\"name\":\"测试\",\"description\":\"d\",\"rules\":\"r\"}"))
                .build();
        HttpResponse<InputStream> raw =
                user.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(raw.statusCode()).isEqualTo(200);
        List<JsonNode> events = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                raw.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode event = JSON.readTree(line);
                if ("ping".equals(event.path("type").asText())) {
                    continue;
                }
                events.add(event);
            }
        }
        assertThat(events).hasSizeGreaterThanOrEqualTo(2);
        // 首事件 meta（上游同序：meta 先于 AI 配置闸）
        assertThat(events.get(0).path("type").asText()).isEqualTo("meta");
        assertThat(events.get(0).path("step").asInt()).isEqualTo(1);
        // 末事件 error 终态（AI 未配置）
        JsonNode last = events.get(events.size() - 1);
        assertThat(last.path("type").asText()).isEqualTo("error");
        assertThat(last.path("message").asText()).contains("AI");
        // 无 result 事件（error 终态无 result——上游同语义）
        assertThat(events.stream().noneMatch(e -> "result".equals(e.path("type").asText())))
                .isTrue();
    }
}
