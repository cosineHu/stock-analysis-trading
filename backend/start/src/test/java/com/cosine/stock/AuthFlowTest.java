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

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1 主缝（票06）：注册 → 登录 → Redis 会话 → 受保护端点 → 登出 全链路。
 * 用 JDK HttpClient 打真实端口（SB4 已移除 TestRestTemplate）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuthFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    /** 每用例独立 client（独立 cookie jar，天然隔离会话）。 */
    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    record Resp(int status, JsonNode body) {
    }

    Resp call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode body = raw.body().isEmpty() ? null : JSON.readTree(raw.body());
        return new Resp(raw.statusCode(), body);
    }

    @Test
    @Order(1)
    void registerLoginSessionLogoutFullFlow() throws Exception {
        HttpClient c = client();

        // 首个注册用户 → ADMIN
        Resp reg = call(c, "POST", "/api/auth/register",
                "{\"username\":\"alice\",\"password\":\"secret123\",\"nickname\":\"Alice\"}");
        assertThat(reg.status()).isEqualTo(200);
        assertThat(reg.body().at("/data/username").asText()).isEqualTo("alice");
        assertThat(reg.body().at("/data/role").asText()).isEqualTo("ADMIN");

        // 登录 → 会话 Cookie 由 CookieManager 自动持有
        Resp login = call(c, "POST", "/api/auth/login",
                "{\"username\":\"alice\",\"password\":\"secret123\"}");
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.body().at("/data/role").asText()).isEqualTo("ADMIN");
        assertThat(c.cookieHandler().map(CookieManager.class::isInstance).orElse(false)).isTrue();
        assertThat(((CookieManager) c.cookieHandler().orElseThrow()).getCookieStore().getCookies()).isNotEmpty();

        // 携会话访问受保护端点（id/nickname 从用户库回填——此前字面量 null）
        Resp me = call(c, "GET", "/api/auth/me", null);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.body().at("/data/username").asText()).isEqualTo("alice");
        assertThat(me.body().at("/data/role").asText()).isEqualTo("ADMIN");
        assertThat(me.body().at("/data/id").asLong()).isGreaterThanOrEqualTo(1L);
        assertThat(me.body().at("/data/nickname").asText()).isEqualTo("Alice");

        // 未登录（新 client）访问被拒
        Resp anon = call(client(), "GET", "/api/auth/me", null);
        assertThat(anon.status()).isEqualTo(401);

        // 登出后会话失效（同一 client 的 cookie 不再有效）
        Resp logout = call(c, "POST", "/api/auth/logout", null);
        assertThat(logout.status()).isEqualTo(200);
        Resp afterLogout = call(c, "GET", "/api/auth/me", null);
        assertThat(afterLogout.status()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void secondUserIsNotAdminAndDuplicateRejected() throws Exception {
        HttpClient c = client();
        Resp reg = call(c, "POST", "/api/auth/register",
                "{\"username\":\"bob\",\"password\":\"secret456\"}");
        assertThat(reg.body().at("/data/role").asText()).isEqualTo("USER");

        Resp dup = call(c, "POST", "/api/auth/register",
                "{\"username\":\"bob\",\"password\":\"secret789\"}");
        assertThat(dup.status()).isEqualTo(400);
        assertThat(dup.body().at("/errCode").asText()).isEqualTo("AUTH-003");
    }

    @Test
    @Order(3)
    void wrongPasswordRejectedAndLockoutAfterThreshold() throws Exception {
        HttpClient c = client();
        for (int i = 0; i < 5; i++) {
            Resp bad = call(c, "POST", "/api/auth/login",
                    "{\"username\":\"bob\",\"password\":\"wrong-pass\"}");
            assertThat(bad.status()).isEqualTo(401);
            assertThat(bad.body().at("/errCode").asText()).isEqualTo("AUTH-004");
        }
        // 第 6 次：即使密码正确也被锁定（AUTH-005）
        Resp locked = call(c, "POST", "/api/auth/login",
                "{\"username\":\"bob\",\"password\":\"secret456\"}");
        assertThat(locked.status()).isEqualTo(401);
        assertThat(locked.body().at("/errCode").asText()).isEqualTo("AUTH-005");
    }

    @Test
    @Order(4)
    void auditTrailWrittenForRegisterAndLogins() {
        Integer registers = jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'USER_REGISTER'", Integer.class);
        Integer failures = jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'USER_LOGIN' AND detail ->> 'result' = 'failure'",
                Integer.class);
        Integer locked = jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'USER_LOGIN' AND detail ->> 'result' = 'locked'",
                Integer.class);
        Integer success = jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'USER_LOGIN' AND detail ->> 'result' = 'success'",
                Integer.class);
        assertThat(registers).isEqualTo(2);
        assertThat(failures).isEqualTo(5);
        assertThat(locked).isEqualTo(1);
        assertThat(success).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(5)
    void noPlaintextPasswordInResponses() throws Exception {
        Resp login = call(client(), "POST", "/api/auth/login",
                "{\"username\":\"alice\",\"password\":\"secret123\"}");
        assertThat(login.body().toString()).doesNotContain("secret123");
    }
}
