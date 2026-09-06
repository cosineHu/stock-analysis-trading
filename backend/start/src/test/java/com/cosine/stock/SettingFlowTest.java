package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票09 S1：配置链解析 + 用户覆盖 + 密钥三件套 全链路。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SettingFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();
    static HttpClient client;
    static int portValue;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeAll
    static void setUp() {
        client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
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

    @Test
    @Order(1)
    void registerSeedAndLogin() throws Exception {
        // 注册表种子（部署种子数据；管理端点后续里程碑）
        jdbc.update("""
                INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, description)
                VALUES
                  ('quota.ai.daily_tokens', 'quota', 'INT', '100000', 'USER', 'AI 每日 token 配额'),
                  ('market.poll.interval_sec', 'market', 'INT', '5', 'SYSTEM', '行情轮询间隔（秒）'),
                  ('secret.tickflow', 'secret', 'STRING', NULL, 'USER', 'TickFlow API Key')
                ON CONFLICT (config_key) DO NOTHING
                """);

        assertThat(call("POST", "/api/auth/register",
                "{\"username\":\"alice\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call("POST", "/api/auth/login",
                "{\"username\":\"alice\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void chainFallsBackToRegistryDefaultThenLayersOverride() throws Exception {
        // 无任何覆盖 → 注册表默认
        JsonNode resolved = call("GET", "/api/settings/resolved/quota.ai.daily_tokens");
        assertThat(Long.parseLong(resolved.at("/body/data/value").asText())).isEqualTo(100000L);
        assertThat(resolved.at("/body/data/source").asText()).isEqualTo("registry_default");

        // SYSTEM 层（user_id=0 约定）
        jdbc.update("""
                INSERT INTO user_config_values (user_id, config_key, value)
                VALUES (0, 'quota.ai.daily_tokens', to_jsonb('200000'::text))
                ON CONFLICT (user_id, config_key) DO UPDATE SET value = EXCLUDED.value
                """);
        resolved = call("GET", "/api/settings/resolved/quota.ai.daily_tokens");
        assertThat(Long.parseLong(resolved.at("/body/data/value").asText())).isEqualTo(200000L);
        assertThat(resolved.at("/body/data/source").asText()).isEqualTo("system");

        // 用户覆盖 → 最高（除密钥）
        assertThat(call("PUT", "/api/settings/user/quota.ai.daily_tokens",
                "{\"value\":\"300000\"}").get("status").asInt()).isEqualTo(200);
        resolved = call("GET", "/api/settings/resolved/quota.ai.daily_tokens");
        assertThat(Long.parseLong(resolved.at("/body/data/value").asText())).isEqualTo(300000L);
        assertThat(resolved.at("/body/data/source").asText()).isEqualTo("user");

        // 删除用户覆盖 → 回落 SYSTEM
        assertThat(call("DELETE", "/api/settings/user/quota.ai.daily_tokens")
                .get("status").asInt()).isEqualTo(200);
        resolved = call("GET", "/api/settings/resolved/quota.ai.daily_tokens");
        assertThat(resolved.at("/body/data/source").asText()).isEqualTo("system");
    }

    @Test
    @Order(3)
    void failClosedValidation() throws Exception {
        JsonNode bad = call("PUT", "/api/settings/user/quota.ai.daily_tokens",
                "{\"value\":\"not-a-number\"}");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        assertThat(bad.at("/body/errCode").asText()).isEqualTo("CFG-002");

        JsonNode unknown = call("GET", "/api/settings/resolved/no.such.key");
        assertThat(unknown.get("status").asInt()).isEqualTo(400);
        assertThat(unknown.at("/body/errCode").asText()).isEqualTo("CFG-001");
    }

    @Test
    @Order(4)
    void secretStoreMaskAuditAndChainTop() throws Exception {
        String plaintext = "sk-tickflow-a1b2c3d4e5f6";

        // 存密钥 → 返回掩码
        JsonNode stored = call("PUT", "/api/settings/secrets/tickflow",
                "{\"value\":\"" + plaintext + "\"}");
        assertThat(stored.get("status").asInt()).isEqualTo(200);
        assertThat(stored.at("/body/data/masked").asText()).isEqualTo("sk-***5f6");

        // 掩码查询
        JsonNode masked = call("GET", "/api/settings/secrets/tickflow");
        assertThat(masked.at("/body/data/masked").asText()).isEqualTo("sk-***5f6");

        // 库中是密文（不含明文片段）且带 key_version
        Integer versions = jdbc.queryForObject(
                "SELECT key_version FROM user_secrets WHERE provider = 'tickflow'", Integer.class);
        assertThat(versions).isEqualTo(1);
        byte[] ciphertext = jdbc.queryForObject(
                "SELECT ciphertext FROM user_secrets WHERE provider = 'tickflow'", byte[].class);
        assertThat(new String(ciphertext)).doesNotContain("tickflow-a1b2");

        // 密钥层在链中最高：secret.tickflow 解析命中用户密钥，但 HTTP 只回掩码（§9.4）
        JsonNode resolved = call("GET", "/api/settings/resolved/secret.tickflow");
        assertThat(resolved.at("/body/data/value").asText()).isEqualTo("sk-***5f6");
        assertThat(resolved.at("/body/data/source").asText()).isEqualTo("user_secret");

        // 读写均入审计
        Integer writes = jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'SECRET_WRITE' AND detail ->> 'provider' = 'tickflow'",
                Integer.class);
        Integer reads = jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'SECRET_READ' AND detail ->> 'provider' = 'tickflow'",
                Integer.class);
        assertThat(writes).isGreaterThanOrEqualTo(1);
        // SECRET_READ 审计的是显式掩码查询；链内 plainValue 消费不重复审计（调用态）
        assertThat(reads).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(5)
    void readonlyConfigRejectsUserOverride() throws Exception {
        jdbc.update("""
                INSERT INTO config_definitions (config_key, category, value_type, default_value, scope)
                VALUES ('internal.build.info', 'system', 'STRING', 'v1', 'READONLY')
                ON CONFLICT (config_key) DO NOTHING
                """);
        JsonNode rejected = call("PUT", "/api/settings/user/internal.build.info",
                "{\"value\":\"hacked\"}");
        assertThat(rejected.get("status").asInt()).isEqualTo(400);
        assertThat(rejected.at("/body/errCode").asText()).isEqualTo("CFG-004");
    }
}
