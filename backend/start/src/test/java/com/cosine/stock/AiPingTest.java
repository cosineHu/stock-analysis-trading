package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票04 S1：/ai/ping 走 WireMock 假 OpenAI 端点端到端（CI 不依赖真实 key）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class AiPingTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final WireMockServer OPENAI_MOCK = new WireMockServer(0);

    static {
        OPENAI_MOCK.start();
        OPENAI_MOCK.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(equalToJson("{\"model\":\"test-model\",\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}]}",
                        true, true))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"id":"cmpl-1","choices":[{"index":0,"message":{"role":"assistant","content":"pong"},"finish_reason":"stop"}],
                                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                                """)));
    }

    @DynamicPropertySource
    static void aiProperties(DynamicPropertyRegistry registry) {
        registry.add("AI_API_KEY", () -> "test-key");
        registry.add("AI_BASE_URL", () -> OPENAI_MOCK.baseUrl() + "/v1");
        registry.add("AI_MODEL_NAME", () -> "test-model");
        registry.add("agentscope.openai.stream", () -> "false");   // 假端点回 JSON，非 SSE
    }

    @AfterAll
    static void stopMock() {
        OPENAI_MOCK.stop();
    }

    static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    JsonNode call(HttpClient client, String path, String body) throws Exception {
        HttpResponse<String> raw = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + raw.body() + "}");
    }

    @Test
    void pingRoundTripsThroughMockedLlm() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        // 注册 + 登录（/ai/ping 在认证链内）
        assertThat(call(client, "/api/auth/register",
                "{\"username\":\"tester\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call(client, "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);

        JsonNode ping = call(client, "/ai/ping", "{\"message\":\"ping\"}");
        assertThat(ping.get("status").asInt()).isEqualTo(200);
        assertThat(ping.at("/body/data/reply").asText()).isEqualTo("pong");
    }

    @Test
    void pingRequiresAuthentication() throws Exception {
        HttpClient anon = HttpClient.newHttpClient();
        HttpResponse<String> raw = anon.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ai/ping"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(raw.statusCode()).isEqualTo(401);
    }
}
