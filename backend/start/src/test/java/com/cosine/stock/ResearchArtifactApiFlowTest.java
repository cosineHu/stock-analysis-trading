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

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M12-P2 研究工件 API 面（VT "research that outlives the chat"）：
 * <ol>
 *   <li><b>创建 → 版本序列</b>——同 subject version 自增（列表页分组摘要）、
 *       context 服务端填充（空历史环境下 phase 如实 null——不猜）；</li>
 *   <li><b>校验 fail-closed</b>——source 白名单外 400、空 conclusion 400
 *       （留痕无正文 = 没有留痕）；</li>
 *   <li><b>导出 markdown</b>——text/markdown、版本倒序、missing 如实段；</li>
 *   <li><b>per-user 隔离</b>——另一账号看不到别人的 subject。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class ResearchArtifactApiFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("artifact-s1");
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

    HttpClient client;
    HttpClient otherClient;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "artuser");
        otherClient = Api.loginClient(port, "artother");
    }

    @Test
    void createThenVersionSequenceThenListSummary() throws Exception {
        var first = Api.call(port, client, "POST", "/api/research-artifacts", """
                {"subject":"600519.SH","title":"首次判断","source":"assistant",
                 "conclusion":"修复初期，防守为主",
                 "evidence":[{"kind":"regime","ref":"latest"},{"kind":"signal","ref":"sig-1"}],
                 "missing":["龙虎榜不可用"]}
                """).get("body");
        assertThat(first.at("/created/version").asInt()).isEqualTo(1);
        assertThat(first.at("/created/id").asText()).startsWith("art_");
        // context 服务端填充（空 regime 历史 → phase 如实 null；自选数 0）
        assertThat(first.at("/created/context/phase").isNull()).isTrue();
        assertThat(first.at("/created/context/watch_count").asInt()).isZero();

        Api.call(port, client, "POST", "/api/research-artifacts", """
                {"subject":"600519.SH","title":"复核","source":"manual",
                 "conclusion":"修复确认，试仓","evidence":[],"missing":[]}
                """);
        // 版本序列（最新在前）
        var versions = Api.call(port, client, "GET",
                "/api/research-artifacts/600519.SH").get("body");
        assertThat(versions.at("/total").asInt()).isEqualTo(2);
        assertThat(versions.at("/versions/0/version").asInt()).isEqualTo(2);
        assertThat(versions.at("/versions/0/missing").size()).isZero();   // missing 如实空
        // 列表分组摘要（方法序无关：只锚 600519.SH 行的计数与最新版本）
        var list = Api.call(port, client, "GET", "/api/research-artifacts").get("body");
        com.fasterxml.jackson.databind.JsonNode row = null;
        for (var s : list.at("/subjects")) {
            if ("600519.SH".equals(s.at("/subject").asText())) {
                row = s;
            }
        }
        assertThat(row).as("subject 行必须在列表").isNotNull();
        assertThat(row.at("/count").asInt()).isEqualTo(2);
        assertThat(row.at("/latest_version").asInt()).isEqualTo(2);
    }

    @Test
    void unknownSourceAndBlankConclusionRejected() throws Exception {
        var badSource = Api.call(port, client, "POST", "/api/research-artifacts", """
                {"subject":"X","source":"twitter","conclusion":"c"}
                """);
        assertThat(badSource.get("status").toString()).matches("4\\d+");
        var blank = Api.call(port, client, "POST", "/api/research-artifacts", """
                {"subject":"X","source":"manual","conclusion":"  "}
                """);
        assertThat(blank.get("status").toString()).matches("4\\d+");
        // 半条证据（缺 ref）被丢——不造证据
        var half = Api.call(port, client, "POST", "/api/research-artifacts", """
                {"subject":"HALF","source":"manual","conclusion":"c",
                 "evidence":[{"kind":"regime"}]}
                """).get("body");
        assertThat(half.at("/created/evidence").size()).isZero();
    }

    @Test
    void exportCarriesMarkdownWithMissingSection() throws Exception {
        var req = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + port
                                + "/api/research-artifacts/600519.SH/export"))
                .GET().build();
        var resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.headers().firstValue("Content-Type").orElse(""))
                .contains("text/markdown");
        String md = new String(resp.body(), StandardCharsets.UTF_8);
        assertThat(md).contains("# 研究档案 · 600519.SH");
        assertThat(md).contains("### 结论").contains("### 证据").contains("### 缺失证据");
        assertThat(md).contains("龙虎榜不可用");
        assertThat(md).contains("修复初期，防守为主");
    }

    @Test
    void otherUserSeesNothing() throws Exception {
        var list = Api.call(port, otherClient, "GET", "/api/research-artifacts").get("body");
        assertThat(list.at("/total").asInt()).isZero();
        var versions = Api.call(port, otherClient, "GET",
                "/api/research-artifacts/600519.SH").get("body");
        assertThat(versions.at("/total").asInt()).isZero();
    }
}
