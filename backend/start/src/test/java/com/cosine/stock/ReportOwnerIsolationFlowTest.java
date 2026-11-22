package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M78 AI 报告 owner 隔离全链 FlowTest：用户 A 存档 → B 列表不可见（跨用户泄漏
 * 修复实证——M78 走查发现 AiReportStore 此前为全局单文件共享面）→ B 删 A 的
 * 落 404 不泄漏存在性 → A 自删成功。双用户独立 cookie 会话（CookieManager 各一）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ReportOwnerIsolationFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();

    /** 独立 cookie 会话（每用户一个 CookieManager，A/B 会话互不可见）。 */
    static HttpClient session() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager()).connectTimeout(Duration.ofSeconds(10)).build();
    }

    static final HttpClient ALICE = session();
    static final HttpClient BOB = session();

    @LocalServerPort
    int port;

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path tempDir;

    @org.springframework.test.context.DynamicPropertySource
    static void isolateDataDir(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> tempDir.toString());
    }

    /** 返回 {status, body}（body 仅 JSON 时落值）。支持 GET/POST/DELETE。 */
    String call(HttpClient client, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "DELETE" -> builder.DELETE();
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String responseBody = raw.body();
        boolean json = responseBody != null
                && (responseBody.trim().startsWith("{") || responseBody.trim().startsWith("["));
        return "{\"status\":" + raw.statusCode() + ",\"body\":"
                + (json ? responseBody : "null") + "}";
    }

    JsonNode json(String raw) throws Exception {
        return JSON.readTree(raw);
    }

    void registerLogin(HttpClient client, String username) throws Exception {
        assertThat(json(call(client, "POST", "/api/auth/register",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}"))
                .get("status").asInt()).isEqualTo(200);
        assertThat(json(call(client, "POST", "/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}"))
                .get("status").asInt()).isEqualTo(200);
    }

    @Test
    void ownerIsolationAcrossUsers() throws Exception {
        registerLogin(ALICE, "rpt_alice");
        registerLogin(BOB, "rpt_bob");

        // A 保存一条复盘报告 → 服务端注入 owner，客户端伪造无效
        JsonNode saved = json(call(ALICE, "POST", "/api/market-recap/reports",
                "{\"content\":\"A的复盘\",\"owner\":\"伪造\"}"));
        assertThat(saved.get("status").asInt()).isEqualTo(200);
        String id = saved.at("/body/report/id").asText();
        assertThat(id).isNotBlank();
        assertThat(saved.at("/body/report/owner").asText())
                .as("owner 服务端权威，客户端伪造被覆盖").isEqualTo("rpt_alice");

        // B 列表不可见；A 可见（at 必须带 /body 前缀——顶层只有 status/body 两键）
        JsonNode forBob = json(call(BOB, "GET", "/api/market-recap/reports", null));
        assertThat(forBob.at("/body/reports").toString()).as("B 不得见 A 的存档").doesNotContain("A的复盘");
        JsonNode forAlice = json(call(ALICE, "GET", "/api/market-recap/reports", null));
        assertThat(forAlice.at("/body/reports").toString()).contains("A的复盘");

        // B 删 A 的 → 404 语义（不泄漏存在性）；A 的条目仍在
        assertThat(json(call(BOB, "DELETE", "/api/market-recap/reports/" + id, null))
                .get("status").asInt()).isEqualTo(404);
        assertThat(json(call(ALICE, "GET", "/api/market-recap/reports", null))
                .at("/body/reports").toString()).contains("A的复盘");

        // A 自删 → 200；再查已空
        assertThat(json(call(ALICE, "DELETE", "/api/market-recap/reports/" + id, null))
                .get("status").asInt()).isEqualTo(200);
        assertThat(json(call(ALICE, "GET", "/api/market-recap/reports", null))
                .at("/body/reports").toString()).doesNotContain("A的复盘");
    }
}
