package com.cosine.stock;

import com.cosine.stock.app.upstream.GitRunner;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 上游同步中心 HTTP 面（票 M7-01）：未登录 401、聚合契约形状（sources/traces/
 * state）、POST refresh 可达、lock 文件删除后 degraded 面（200 + degraded=true
 * + sources 空——spec Q3 只读面无 4xx 语义）。GitRunner 以 @Primary Fake 替换
 * （不触真实 git/公网，hermetic）；docs-dir 指 @TempDir 现写 fixture。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UpstreamApiFlowTest {

    // @DynamicPropertySource 求值早于实例注入，须自行建临时目录并现写 fixture
    static final Path docsDir = createDocsDir();

    static Path createDocsDir() {
        try {
            Path dir = Files.createTempDirectory("upstream-m7-docs");
            Files.writeString(dir.resolve("upstream-lock.yaml"), """
                    sidecars:
                      vibe-trading:
                        repo: https://github.com/HKUDS/Vibe-Trading
                        pinned_commit: 5c2766f9eca2aaaa
                        integration: [mcp://vibe-trading-mcp]
                    frameworks:
                      tick-stock-panel:
                        repo: https://github.com/shy3130/tick-stock-panel
                        pinned_commit: e9359c4fa77ebbbb
                        cadence: 每 checkpoint
                    """);
            Files.writeString(dir.resolve("port-trace.yaml"), """
                    traces:
                      - java_class: FuyaoClient
                        upstream:
                          repo: financial-api
                          path: src/api/
                        baseline_commit: 765513c26160dddd
                        status: ported
                        milestone: M1
                    """);
            return dir;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.upstream.docs-dir", () -> docsDir.toAbsolutePath().toString());
        registry.add("app.data.dir", () -> docsDir.getParent().toString());
        registry.add("app.pipeline.enabled", () -> "false");
    }

    @TestConfiguration
    static class FakeGitConfig {
        /** 两上游 ls-remote 均返回「pinned + 尾巴」→ 全 synced；rev-list 给 3。 */
        @Bean
        @Primary
        GitRunner fakeGitRunner() {
            return gitArgs -> {
                String joined = String.join(" ", gitArgs);
                if (joined.startsWith("rev-list")) {
                    return "3";
                }
                if (joined.contains("HKUDS/Vibe-Trading")) {
                    return "5c2766f9eca2aaaadeadbeef\tHEAD";
                }
                if (joined.contains("tick-stock-panel")) {
                    return "e9359c4fa77ebbbbdeadbeef\tHEAD";
                }
                return null;
            };
        }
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

    static HttpClient admin;

    @BeforeAll
    void loginAdmin() throws Exception {
        admin = Api.loginClient(port, "upstream_admin");
    }

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET", "/api/upstream/checkpoints")
                .get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "POST", "/api/upstream/refresh")
                .get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void checkpointsContractShape() throws Exception {
        JsonNode resp = Api.call(port, admin, "GET", "/api/upstream/checkpoints");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/degraded").asBoolean()).isFalse();
        assertThat(resp.at("/body/generated_at").asText()).isNotBlank();
        JsonNode sources = resp.at("/body/sources");
        assertThat(sources.isArray()).isTrue();
        assertThat(sources.size()).isEqualTo(2);
        assertThat(sources.get(0).get("name").asText()).isEqualTo("vibe-trading");
        assertThat(sources.get(0).get("tier").asText()).isEqualTo("sidecar");
        assertThat(sources.get(0).get("state").asText()).isEqualTo("synced");
        assertThat(sources.get(0).get("upstream_head").asText()).startsWith("5c2766f9eca2");
        assertThat(sources.get(0).get("integration").isArray()).isTrue();
        assertThat(sources.get(1).get("name").asText()).isEqualTo("tick-stock-panel");
        assertThat(sources.get(1).get("behind_count").asInt()).isEqualTo(3);
        assertThat(sources.get(1).get("advice").asText()).contains("subtree pull");
        JsonNode traces = resp.at("/body/traces");
        assertThat(traces.size()).isEqualTo(1);
        assertThat(traces.get(0).get("java_class").asText()).isEqualTo("FuyaoClient");
        assertThat(traces.get(0).get("baseline").asText()).isEqualTo("765513c26160");
        assertThat(traces.get(0).get("paths").asText()).isEqualTo("src/api/");
    }

    @Test
    @Order(3)
    void refreshEndpointReachable() throws Exception {
        JsonNode resp = Api.call(port, admin, "POST", "/api/upstream/refresh");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/sources").size()).isEqualTo(2);
    }

    @Test
    @Order(4)
    void missingLockDegradesGracefully() throws Exception {
        Files.deleteIfExists(docsDir.resolve("upstream-lock.yaml"));
        JsonNode resp = Api.call(port, admin, "POST", "/api/upstream/refresh");
        assertThat(resp.get("status").asInt()).as("只读面降级不抛错").isEqualTo(200);
        assertThat(resp.at("/body/degraded").asBoolean()).isTrue();
        assertThat(resp.at("/body/sources").size()).isZero();
        assertThat(resp.at("/body/note").asText()).contains("上游 lock 不可读");
    }
}
