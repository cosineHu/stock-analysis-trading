package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 管道任务端点空形占位（M4 收口小修）：Layout 数据同步指示器轮询
 * {@code GET /api/pipeline/jobs} → {active_id: null, jobs: []}（无 toast 噪音）；
 * 任务操作面 /run、/jobs/{id}、/jobs/{id}/cancel → 501 {detail}（未启用态同款）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class PipelineJobsPlaceholderFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("pipeline-placeholder-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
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

    @Test
    @Timeout(300)
    void jobsListIsEmptyShapeAndOperationsNotEnabled() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10)).build();
        String base = "http://127.0.0.1:" + port;
        // 注册前置（首个注册用户自动 ADMIN；已存在则 400 忽略），后登录拿会话
        client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/register"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\":\"admin\",\"password\":\"secret123\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> loginResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"username\":\"admin\",\"password\":\"secret123\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(loginResp.statusCode()).isEqualTo(200);

        HttpResponse<String> jobs = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/pipeline/jobs?limit=1")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(jobs.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(jobs.body());
        assertThat(body.path("active_id").isNull()).isTrue();
        assertThat(body.path("jobs").isArray()).isTrue();
        assertThat(body.path("jobs").size()).isZero();

        HttpResponse<String> run = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/pipeline/run")).POST(
                        HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(run.statusCode()).isEqualTo(501);
        assertThat(JSON.readTree(run.body()).path("detail").asText()).contains("未启用");

        HttpResponse<String> cancel = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/pipeline/jobs/xyz/cancel")).POST(
                        HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(cancel.statusCode()).isEqualTo(501);
    }
}
