package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 知识库雏形 FlowTest（§10.9）：列表（未写结论 has_conclusion=false 如实）→
 * 详情（content_html 随行）→ ADMIN 写结论（200 + 回读逐字）→ 非 ADMIN KNOW-403
 * 403 → fail-closed 校验 KNOW-001 400 → 不存在 REPORT-NF 404。零编造：conclusion
 * 无预填，写入前后状态断言。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KnowledgeFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();
    static final ConcurrentMap<String, HttpClient> CLIENTS = new ConcurrentHashMap<>();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    static HttpClient client(String name) {
        return CLIENTS.computeIfAbsent(name,
                k -> HttpClient.newBuilder().cookieHandler(new CookieManager()).build());
    }

    JsonNode call(String clientName, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client(clientName).send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        String responseBody = raw.body();
        boolean json = responseBody != null && responseBody.trim().startsWith("{");
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":"
                + (json ? responseBody : "null") + "}");
    }

    void registerAndLogin(String name) throws Exception {
        assertThat(call(name, "POST", "/api/auth/register",
                "{\"username\":\"" + name + "\",\"password\":\"secret123\"}")
                .get("status").asInt()).isEqualTo(200);
        assertThat(call(name, "POST", "/api/auth/login",
                "{\"username\":\"" + name + "\",\"password\":\"secret123\"}")
                .get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(0)
    void seedUsersAndReports() throws Exception {
        // 首用户 = ADMIN（auth 体系既有语义）
        registerAndLogin("admin");
        registerAndLogin("plain");
        // 种子日报两行（provenance NOT NULL → '{}'）
        jdbc.update("""
                INSERT INTO reports (id, period, trade_date, title, content_html, provenance)
                VALUES ('rpt-kb-1', 'close', DATE '2026-09-10', '收盘日报（知识库样例）',
                        '<html><body><h1>收盘日报</h1></body></html>', '{}'::jsonb),
                       ('rpt-kb-2', 'morning', DATE '2026-09-11', '晨报（知识库样例）',
                        '<html><body><h1>晨报</h1></body></html>', '{}'::jsonb)
                """);
    }

    /**
     * 用户体系 v2 契约反转：知识库列表为公共只读面（匿名 200，docs/user-system.md）；
     * 写结论（PUT）仍认证挂 userId。
     */
    @Test
    @Order(1)
    void listRequiresLogin() throws Exception {
        assertThat(call("anon", "GET", "/api/knowledge/entries", null).get("status").asInt())
                .isEqualTo(200);
    }

    @Test
    @Order(2)
    void listShowsEntriesWithoutConclusionByDefault() throws Exception {
        JsonNode resp = call("admin", "GET", "/api/knowledge/entries?limit=50", null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode items = resp.at("/body/items");
        assertThat(items.size()).isGreaterThanOrEqualTo(2);
        JsonNode mine = items.valueStream()
                .filter(i -> "rpt-kb-1".equals(i.at("/id").asText()))
                .findFirst().orElseThrow();
        assertThat(mine.at("/has_conclusion").asBoolean()).isFalse();
        assertThat(mine.at("/conclusion").isNull()).isTrue();
        assertThat(mine.at("/title").asText()).contains("知识库样例");
    }

    @Test
    @Order(3)
    void detailCarriesContentHtml() throws Exception {
        JsonNode resp = call("plain", "GET", "/api/knowledge/entries/rpt-kb-1", null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/entry/id").asText()).isEqualTo("rpt-kb-1");
        assertThat(resp.at("/body/content_html").asText()).contains("收盘日报");
    }

    @Test
    @Order(4)
    void putConclusionRequiresAdmin() throws Exception {
        JsonNode resp = call("plain", "PUT", "/api/knowledge/entries/rpt-kb-1/conclusion",
                "{\"win_rate\":0.62,\"cumulative_return\":0.18,\"benchmark\":\"沪深300\"}");
        assertThat(resp.get("status").asInt()).isEqualTo(403);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("KNOW-403");
    }

    @Test
    @Order(5)
    void putConclusionFailClosedOnInvalidPayload() throws Exception {
        JsonNode badRate = call("admin", "PUT", "/api/knowledge/entries/rpt-kb-1/conclusion",
                "{\"win_rate\":1.5,\"cumulative_return\":0.18,\"benchmark\":\"沪深300\"}");
        assertThat(badRate.get("status").asInt()).isEqualTo(400);
        assertThat(badRate.at("/body/errCode").asText()).isEqualTo("KNOW-001");

        JsonNode noBench = call("admin", "PUT", "/api/knowledge/entries/rpt-kb-1/conclusion",
                "{\"win_rate\":0.6,\"cumulative_return\":0.18,\"benchmark\":\"\"}");
        assertThat(noBench.get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(6)
    void adminWritesConclusionAndListReflectsIt() throws Exception {
        JsonNode resp = call("admin", "PUT", "/api/knowledge/entries/rpt-kb-1/conclusion",
                "{\"win_rate\":0.62,\"cumulative_return\":0.18,\"benchmark\":\"沪深300\","
                        + "\"summary\":\"样本策略跑赢基准\"}");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/ok").asBoolean()).isTrue();
        assertThat(resp.at("/body/entry/has_conclusion").asBoolean()).isTrue();
        assertThat(resp.at("/body/entry/conclusion/win_rate").asDouble()).isEqualTo(0.62);
        assertThat(resp.at("/body/entry/conclusion/benchmark").asText()).isEqualTo("沪深300");
        assertThat(resp.at("/body/entry/conclusion/written_at").asText()).isNotBlank();

        JsonNode list = call("plain", "GET", "/api/knowledge/entries", null);
        JsonNode mine = list.at("/body/items").valueStream()
                .filter(i -> "rpt-kb-1".equals(i.at("/id").asText()))
                .findFirst().orElseThrow();
        assertThat(mine.at("/has_conclusion").asBoolean()).isTrue();
        assertThat(mine.at("/conclusion/cumulative_return").asDouble()).isEqualTo(0.18);

        JsonNode detail = call("plain", "GET", "/api/knowledge/entries/rpt-kb-1", null);
        assertThat(detail.at("/body/entry/conclusion/summary").asText()).contains("跑赢基准");
    }

    @Test
    @Order(7)
    void unknownEntryReturnsReportNotFound404() throws Exception {
        JsonNode resp = call("admin", "GET", "/api/knowledge/entries/no-such-report", null);
        assertThat(resp.get("status").asInt()).isEqualTo(404);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("REPORT-NF");
    }
}
