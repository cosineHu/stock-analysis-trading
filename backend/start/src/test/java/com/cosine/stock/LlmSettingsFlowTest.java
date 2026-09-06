package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票16 S1：设置中心 LLM 配置全链路 —— CRUD + 掩码 + 审计 +
 * 连通性测试成功/失败两路（WireMock 假端点）+ ai_usage_logs 落库。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LlmSettingsFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final WireMockServer LLM_MOCK = new WireMockServer(0);

    static final ObjectMapper JSON = new ObjectMapper();
    static HttpClient client;
    static int portValue;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeAll
    static void setUp() {
        LLM_MOCK.start();
        // 成功路：OpenAI chat/completions 形状，回 usage
        LLM_MOCK.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"id":"cmpl-16","choices":[{"index":0,"message":{"role":"assistant","content":"pong"},
                                 "finish_reason":"stop"}],
                                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                                """)));
        // 失败路：上游 500
        LLM_MOCK.stubFor(post(urlPathEqualTo("/v2/chat/completions"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withStatus(500)
                        .withBody("{\"error\":{\"message\":\"upstream exploded\"}}")));
        client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @AfterAll
    static void stopMock() {
        LLM_MOCK.stop();
    }

    @BeforeEach
    void capturePort() {
        portValue = port;
    }

    JsonNode call(String method, String path) throws Exception {
        return call(method, path, null);
    }

    JsonNode call(String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + portValue + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + raw.body() + "}");
    }

    long createConfig(String name, String providerType, String path, String purpose,
                      boolean enabled) throws Exception {
        JsonNode created = call("POST", "/api/settings/llm", """
                {"name":"%s","providerType":"%s","baseUrl":"%s%s","modelName":"test-model",
                 "purpose":"%s","enabled":%s,"isDefault":false,"apiKey":"sk-test-abc12345"}
                """.formatted(name, providerType, LLM_MOCK.baseUrl(), path, purpose, enabled));
        assertThat(created.get("status").asInt()).isEqualTo(200);
        return created.at("/body/data/id").asLong();
    }

    @Test
    @Order(1)
    void registerAndLogin() throws Exception {
        assertThat(call("POST", "/api/auth/register",
                "{\"username\":\"bob\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call("POST", "/api/auth/login",
                "{\"username\":\"bob\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void rejectsInvalidProviderMissingFieldsAndPurpose() throws Exception {
        // 非法供应商类型被拒（AC1）
        JsonNode badProvider = call("POST", "/api/settings/llm",
                "{\"name\":\"x\",\"providerType\":\"nope\",\"modelName\":\"m\",\"purpose\":\"REPORT\"}");
        assertThat(badProvider.get("status").asInt()).isEqualTo(400);
        assertThat(badProvider.at("/body/errCode").asText()).isEqualTo("LLM-001");

        // schema fail-closed：openai_compatible 缺 base_url、缺 model_name（AC1）
        JsonNode noBaseUrl = call("POST", "/api/settings/llm",
                "{\"name\":\"x\",\"providerType\":\"openai_compatible\",\"modelName\":\"m\",\"purpose\":\"REPORT\"}");
        assertThat(noBaseUrl.get("status").asInt()).isEqualTo(400);
        assertThat(noBaseUrl.at("/body/errCode").asText()).isEqualTo("LLM-002");

        JsonNode noModel = call("POST", "/api/settings/llm",
                "{\"name\":\"x\",\"providerType\":\"deepseek\",\"purpose\":\"REPORT\"}");
        assertThat(noModel.get("status").asInt()).isEqualTo(400);
        assertThat(noModel.at("/body/errCode").asText()).isEqualTo("LLM-002");

        // 非法 purpose
        JsonNode badPurpose = call("POST", "/api/settings/llm",
                "{\"name\":\"x\",\"providerType\":\"deepseek\",\"modelName\":\"m\",\"purpose\":\"NOPE\"}");
        assertThat(badPurpose.get("status").asInt()).isEqualTo(400);
        assertThat(badPurpose.at("/body/errCode").asText()).isEqualTo("LLM-005");
    }

    @Test
    @Order(3)
    void createConfigStoresEncryptedKeyAndReturnsMask() throws Exception {
        JsonNode created = call("POST", "/api/settings/llm", """
                {"name":"mock-openai","providerType":"openai_compatible","baseUrl":"%s/v1",
                 "modelName":"test-model","purpose":"REPORT","enabled":true,"isDefault":false,
                 "apiKey":"sk-test-abc12345"}
                """.formatted(LLM_MOCK.baseUrl()));
        assertThat(created.get("status").asInt()).isEqualTo(200);
        long configId = created.at("/body/data/id").asLong();
        assertThat(configId).isPositive();
        // API 只回掩码（AC4）
        assertThat(created.at("/body/data/maskedApiKey").asText()).isEqualTo("sk-***345");
        assertThat(created.at("/body/data/providerType").asText()).isEqualTo("openai_compatible");
        assertThat(created.at("/body/data/purpose").asText()).isEqualTo("REPORT");

        // 库中是密文（不含明文片段），provider 约定 llm-config:{id}（AC4）
        Integer secrets = jdbc.queryForObject(
                "SELECT count(*) FROM user_secrets WHERE provider = ? AND key_version = 1",
                Integer.class, "llm-config:" + configId);
        assertThat(secrets).isEqualTo(1);
        byte[] ciphertext = jdbc.queryForObject(
                "SELECT ciphertext FROM user_secrets WHERE provider = ?",
                byte[].class, "llm-config:" + configId);
        assertThat(new String(ciphertext)).doesNotContain("sk-test-abc12345");
    }

    @Test
    @Order(4)
    void listMasksKeysAndRejectsDuplicateName() throws Exception {
        JsonNode list = call("GET", "/api/settings/llm/list");
        assertThat(list.get("status").asInt()).isEqualTo(200);
        String raw = list.at("/body/data").toString();
        assertThat(raw).doesNotContain("sk-test-abc12345");        // 明文不出现在响应（AC4）
        assertThat(raw).contains("sk-***345");

        // 同名配置被拒（UNIQUE(user_id, name) 领域前置校验）
        JsonNode dup = call("POST", "/api/settings/llm", """
                {"name":"mock-openai","providerType":"deepseek","modelName":"test-model",
                 "purpose":"DEFAULT","apiKey":"sk-other-123456"}
                """);
        assertThat(dup.get("status").asInt()).isEqualTo(400);
        assertThat(dup.at("/body/errCode").asText()).isEqualTo("LLM-004");
    }

    @Test
    @Order(5)
    void testEndpointSuccessRecordsUsageAndHitsStubWithKey() throws Exception {
        long configId = jdbc.queryForObject(
                "SELECT id FROM user_llm_configs WHERE name = 'mock-openai'", Long.class);

        JsonNode result = call("POST", "/api/settings/llm/" + configId + "/test", null);
        assertThat(result.get("status").asInt()).isEqualTo(200);
        assertThat(result.at("/body/data/ok").asBoolean()).isTrue();
        assertThat(result.at("/body/data/reply").asText()).isEqualTo("pong");
        assertThat(result.at("/body/data/latencyMs").asLong()).isGreaterThanOrEqualTo(0);

        // 请求形状：Bearer 密钥 + 1-token ping（api_key 只进头，绝不出现在响应/流水）
        LLM_MOCK.verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withHeader("Authorization", equalTo("Bearer sk-test-abc12345"))
                .withRequestBody(equalToJson("""
                        {"model":"test-model","messages":[{"role":"user","content":"ping"}],
                         "max_tokens":1,"stream":false}
                        """, true, true)));

        // 调用记录入 ai_usage_logs（AC5：user/model/purpose/tokens/latency）
        Integer usageRows = jdbc.queryForObject("""
                SELECT count(*) FROM ai_usage_logs u
                WHERE u.model_name = 'test-model' AND u.purpose = 'REPORT'
                  AND u.total_tokens = 2 AND u.latency_ms IS NOT NULL
                  AND u.user_id = (SELECT id FROM users WHERE username = 'bob')
                """, Integer.class);
        assertThat(usageRows).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(6)
    void testEndpointUpstreamFailureReturnsOkFalseNot500() throws Exception {
        long configId = createConfig("mock-fail", "deepseek", "/v2", "DEFAULT", true);

        JsonNode result = call("POST", "/api/settings/llm/" + configId + "/test", null);
        assertThat(result.get("status").asInt()).isEqualTo(200);       // 不向客户端抛 500
        assertThat(result.at("/body/data/ok").asBoolean()).isFalse();
        assertThat(result.at("/body/data/error").asText()).contains("500");
        assertThat(result.at("/body/data/reply").isNull()).isTrue();
        // 失败响应绝不回显 api_key
        assertThat(result.toString()).doesNotContain("sk-test-abc12345");

        // 失败调用也入流水（tokens 如实 NULL）
        Integer failedRows = jdbc.queryForObject("""
                SELECT count(*) FROM ai_usage_logs
                WHERE provider_type = 'deepseek' AND model_name = 'test-model'
                  AND total_tokens IS NULL AND latency_ms IS NOT NULL
                  AND user_id = (SELECT id FROM users WHERE username = 'bob')
                """, Integer.class);
        assertThat(failedRows).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(7)
    void disabledConfigExcludedFromChainButStillExplicitlyTestable() throws Exception {
        long configId = createConfig("mock-disabled", "openai_compatible", "/v1", "REPORT", false);
        // enabled=false 不进生效链（生效链过滤在 S3/解析单测覆盖），
        // 但显式按 id 的连通性测试放行（先测试后启用）
        JsonNode result = call("POST", "/api/settings/llm/" + configId + "/test", null);
        assertThat(result.get("status").asInt()).isEqualTo(200);
        assertThat(result.at("/body/data/ok").asBoolean()).isTrue();
        assertThat(result.at("/body/data/reply").asText()).isEqualTo("pong");
    }

    @Test
    @Order(8)
    void deleteRemovesConfigSecretAndAudits() throws Exception {
        long configId = createConfig("mock-doomed", "kimi", "/v2", "REPORT", true);
        assertThat(call("DELETE", "/api/settings/llm/" + configId).get("status").asInt()).isEqualTo(200);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM user_llm_configs WHERE id = ?", Integer.class, configId)).isZero();
        // 孤儿密文清理 + SECRET_DELETE 审计（AC4）
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM user_secrets WHERE provider = ?",
                Integer.class, "llm-config:" + configId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'SECRET_DELETE' AND detail ->> 'provider' = ?",
                Integer.class, "llm-config:" + configId)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(9)
    void configChangesAndSecretWritesAreAudited() {
        // LLM_CONFIG_CHANGE 审计（create/update/delete）
        Integer changes = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs a
                WHERE a.action = 'LLM_CONFIG_CHANGE'
                  AND a.user_id = (SELECT id FROM users WHERE username = 'bob')
                  AND a.detail ->> 'op' IN ('create', 'delete')
                """, Integer.class);
        assertThat(changes).isGreaterThanOrEqualTo(2);
        // SECRET_WRITE 审计（api_key 落 user_secrets 时产生，票09 体系）
        Integer writes = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs a
                WHERE a.action = 'SECRET_WRITE'
                  AND a.user_id = (SELECT id FROM users WHERE username = 'bob')
                  AND a.detail ->> 'provider' LIKE 'llm-config:%'
                """, Integer.class);
        assertThat(writes).isGreaterThanOrEqualTo(1);
    }
}
