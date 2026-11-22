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
 * M80 fail-closed 面板拒绝契约 FlowTest：config-backup（备份打包/解析/恢复链未建）
 * 与 upgrade-guard（无程序目录可扫描/无归档可恢复）的端点在未建链部署上必须
 * <b>如实拒绝</b>——400 + errCode 结构化体，永不 500、永不虚报空备份/空清单
 * （「不回 enabled:true 空清单——那会让卡片展开一堆按钮，点了全是错误」）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class FailClosedPanelsFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();

    static final HttpClient SESSION = HttpClient.newBuilder()
            .cookieHandler(new CookieManager()).connectTimeout(Duration.ofSeconds(10)).build();

    @LocalServerPort
    int port;

    /** 返回 {status, body}（body 仅 JSON 时落值；byte[]/非 JSON 体如实 null）。 */
    JsonNode call(String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = SESSION.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String responseBody = raw.body();
        boolean json = responseBody != null && responseBody.trim().startsWith("{");
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":"
                + (json ? responseBody : "null") + "}");
    }

    @Test
    void failClosedPanelsHonestRejection() throws Exception {
        // 认证面（端点落 authenticated()；先注册登录拿会话）
        assertThat(call("POST", "/api/auth/register",
                "{\"username\":\"fc_probe\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call("POST", "/api/auth/login",
                "{\"username\":\"fc_probe\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);

        // upgrade-guard/status：不虚报可用（enabled=false + reason + 空清单）
        JsonNode status = call("GET", "/api/upgrade-guard/status", null);
        assertThat(status.get("status").asInt()).isEqualTo(200);
        assertThat(status.at("/body/enabled").asBoolean()).isFalse();
        assertThat(status.at("/body/reason").asText()).isNotBlank();
        assertThat(status.at("/body/scanning").asBoolean()).isFalse();
        assertThat(status.at("/body/pending_report").isNull()).isTrue();
        assertThat(status.at("/body/modified").isArray()).isTrue();
        assertThat(status.at("/body/added").isArray()).isTrue();

        // upgrade-guard 写面：结构化拒绝（400 + UPGRADE-GUARD-501），永不 500
        for (String path : new String[]{
                "/api/upgrade-guard/scan", "/api/upgrade-guard/restore", "/api/upgrade-guard/dismiss-report"}) {
            JsonNode r = call("POST", path, "{}");
            assertThat(r.get("status").asInt()).as("%s 须 400 结构化拒绝", path).isEqualTo(400);
            assertThat(r.at("/body/errCode").asText()).isEqualTo("UPGRADE-GUARD-501");
            assertThat(r.at("/body/errMessage").asText()).isNotBlank();
        }

        // config-backup 三面：打包/解析/恢复链未建 → 400 + PANEL_DISABLED 语义
        JsonNode export = call("GET", "/api/config-backup/export", null);
        assertThat(export.get("status").asInt()).isEqualTo(400);
        assertThat(export.at("/body/errCode").asText()).isEqualTo("PANEL-001");

        JsonNode inspect = call("POST", "/api/config-backup/inspect", "{}");
        assertThat(inspect.get("status").asInt()).isEqualTo(400);
        assertThat(inspect.at("/body/errCode").asText()).isEqualTo("PANEL-001");

        JsonNode apply = call("POST", "/api/config-backup/apply", "{}");
        assertThat(apply.get("status").asInt()).isEqualTo(400);
        assertThat(apply.at("/body/errCode").asText()).isEqualTo("PANEL-001");
    }
}
