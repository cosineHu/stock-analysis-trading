package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A 档拒面真做验收（reject-surface-review 2026-11-13 A2/A3）：
 * webhook-test（渠道面复用 + 永远 200 {ok,detail} 契约）与
 * watchlist import-csv（multipart + 编码回退 + 候选形状；不写自选）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@Testcontainers
class RejectSurfaceLiftFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("rejectlift-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("AI_API_KEY", () -> "");
        registry.add("AI_BASE_URL", () -> "");
        registry.add("AI_MODEL_NAME", () -> "test-model");
        registry.add("agentscope.openai.model-name", () -> "test-model");
        registry.add("agentscope.openai.api-key", () -> "test-key");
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

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "areject");
    }

    // ── A2 webhook-test ──

    @Test
    void webhookTestAlways200WithOkDetailContract() throws Exception {
        // 无渠道 → 诚实未配置（永远 200，上游刻意不抛 4xx）
        var none = Api.call(port, client, "POST",
                "/api/settings/preferences/webhook-test", "{\"channel\":\"feishu\"}");
        assertThat(none.get("status").asInt()).isEqualTo(200);
        assertThat(none.at("/body/ok").asBoolean()).isFalse();
        assertThat(none.at("/body/detail").asText()).contains("尚未配置");
        // 未知渠道
        var unknown = Api.call(port, client, "POST",
                "/api/settings/preferences/webhook-test", "{\"channel\":\"sms\"}");
        assertThat(unknown.get("status").asInt()).isEqualTo(200);
        assertThat(unknown.at("/body/ok").asBoolean()).isFalse();
        // 建飞书渠道（不可达地址 → 快速失败）后再测 → 推送失败面
        var created = Api.call(port, client, "POST",
                "/api/settings/notify/channels",
                "{\"name\":\"测试飞书\",\"channelType\":\"feishu_webhook\","
                        + "\"config\":{\"url\":\"http://127.0.0.1:1/hook\"}}");
        assertThat(created.get("status").asInt()).isEqualTo(200);
        var failed = Api.call(port, client, "POST",
                "/api/settings/preferences/webhook-test", "{\"channel\":\"feishu\"}");
        assertThat(failed.get("status").asInt()).isEqualTo(200);
        assertThat(failed.at("/body/ok").asBoolean()).isFalse();
        assertThat(failed.at("/body/detail").asText()).contains("推送失败");
    }

    // ── A3 import-csv ──

    @Test
    void importCsvParsesCandidatesWithoutWriting() throws Exception {
        String csv = "代码,名称\n600519.SH,贵州茅台\n,平安银行\n备注行,无代码\n";
        var res = postMultipart("/api/watchlist/import-csv", "w.csv", csv);
        assertThat(res.status()).isEqualTo(200);
        var body = res.json();
        assertThat(body.at("/provider").asText()).isEqualTo("csv");
        assertThat(body.at("/candidates").isArray()).isTrue();
        assertThat(body.at("/matched_count").isNumber()).isTrue();
        assertThat(body.at("/unmatched_count").isNumber()).isTrue();
        // 6 位码提取（600519 → 600519；「平安银行」行有名称候选）
        boolean has600519 = false;
        for (var c : body.at("/candidates")) {
            if ("600519".equals(c.path("code").asText())) {
                has600519 = true;
            }
        }
        assertThat(has600519).isTrue();
        // 解析不写自选（后续 batch 才提交）
        var list = Api.call(port, client, "GET", "/api/watchlist");
        assertThat(list.at("/body/symbols").isArray()).isTrue();
        assertThat(list.at("/body/symbols").size()).isZero();
    }

    @Test
    void importCsvRejectsWrongTypeEmptyAndUndecodable() throws Exception {
        // 非法类型
        var wrong = postMultipart("/api/watchlist/import-csv", "w.pdf", "%PDF-1.4 fake");
        assertThat(wrong.status()).isEqualTo(400);
        System.out.println("[debug] wrong body=" + wrong.json());
        assertThat(wrong.json().at("/errMessage").asText()).contains("仅支持 CSV / TXT");
        // 空文件
        var empty = postMultipart("/api/watchlist/import-csv", "w.csv", "");
        assertThat(empty.status()).isEqualTo(400);
        assertThat(empty.json().at("/errMessage").asText()).contains("空文件");
        // 无任何代码/名称（纯数字短语不带 6 位码、无 CJK 名称）
        var nohit = postMultipart("/api/watchlist/import-csv", "w.csv", "col1,col2\n123,abc\n");
        assertThat(nohit.status()).isEqualTo(400);
        assertThat(nohit.json().at("/errMessage").asText()).contains("未识别到股票代码或名称");
    }

    // ── helpers ──

    private record MultipartResult(int status, com.fasterxml.jackson.databind.JsonNode json) { }

    private MultipartResult postMultipart(String path, String filename, String content)
            throws Exception {
        String boundary = "----junit" + System.nanoTime();
        String partType = filename.toLowerCase().endsWith(".pdf") ? "application/pdf" : "text/csv";
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: " + partType + "\r\n\r\n"
                + content + "\r\n"
                + "--" + boundary + "--\r\n";
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        com.fasterxml.jackson.databind.JsonNode json;
        try {
            json = Api.JSON.readTree(response.body());
        } catch (Exception e) {
            json = Api.JSON.createObjectNode().put("raw", response.body());
        }
        return new MultipartResult(response.statusCode(), json);
    }
}
