package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 注册策略变体（票06 AC3）：CLOSED 拒绝、INVITE 仅正确邀请码可注册。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = {
        "app.auth.registration-strategy=INVITE",
        "app.auth.invite-code=ZEN-2026"
})
class RegistrationStrategyTest {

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

    JsonNode post(String path, String body) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        HttpResponse<String> raw = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + raw.body() + "}");
    }

    @Test
    void inviteStrategyAcceptsCorrectCodeAndRejectsWrong() throws Exception {
        JsonNode wrong = post("/api/auth/register",
                "{\"username\":\"carol\",\"password\":\"secret123\",\"inviteCode\":\"BAD\"}");
        assertThat(wrong.get("status").asInt()).isEqualTo(400);
        assertThat(wrong.at("/body/errCode").asText()).isEqualTo("AUTH-002");

        JsonNode ok = post("/api/auth/register",
                "{\"username\":\"carol\",\"password\":\"secret123\",\"inviteCode\":\"ZEN-2026\"}");
        assertThat(ok.get("status").asInt()).isEqualTo(200);
        assertThat(ok.at("/body/data/username").asText()).isEqualTo("carol");
        assertThat(ok.at("/body/data/role").asText()).isEqualTo("ADMIN");   // 全新库首用户
    }
}
