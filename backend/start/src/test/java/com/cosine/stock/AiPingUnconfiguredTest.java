package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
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
 * 票04：未配置 key 时 /ai/ping 返回引导错误（AI-101），不抛堆栈。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = {"AI_API_KEY=", "AI_BASE_URL="})
class AiPingUnconfiguredTest {

    static final ObjectMapper JSON = new ObjectMapper();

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
    void unconfiguredKeyReturnsGuidanceNotStacktrace() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        assertThat(call(client, "/api/auth/register",
                "{\"username\":\"nobody\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call(client, "/api/auth/login",
                "{\"username\":\"nobody\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);

        JsonNode ping = call(client, "/ai/ping", "{\"message\":\"ping\"}");
        assertThat(ping.get("status").asInt()).isEqualTo(400);
        assertThat(ping.at("/body/errCode").asText()).isEqualTo("AI-101");
        assertThat(ping.at("/body/errMessage").asText()).contains("AI_API_KEY");
    }

    JsonNode call(HttpClient client, String path, String body) throws Exception {
        HttpResponse<String> raw = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + raw.body() + "}");
    }
}
