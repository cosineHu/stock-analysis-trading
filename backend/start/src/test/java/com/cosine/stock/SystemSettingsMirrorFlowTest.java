package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import org.junit.jupiter.api.BeforeAll;import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * dashboard-settings-mirror 票01：settings 面 AI/数据源投影（配置态分支）。
 * AI_* env 经 DynamicPropertySource 注入 Spring 属性源（FuyaoKeyResolver 同款路径），
 * 断言 /api/settings ai_* 真实化、/api/settings/data-sources 形状、
 * /api/strategies/ai/status 配置态；未配置分支由 OverviewMarketFlowTest 顺带覆盖。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class SystemSettingsMirrorFlowTest {

    static final String AI_KEY = "sk-1234567890wxyz";

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("s01-settings-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("AI_API_KEY", () -> AI_KEY);
        registry.add("AI_BASE_URL", () -> "https://api.deepseek.com");
        registry.add("AI_MODEL_NAME", () -> "deepseek-flash");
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
        client = Api.loginClient(port, "as01");
    }

    @Test
    void settingsProjectsRealAiConfig() throws Exception {
        var body = Api.call(port, client, "GET", "/api/settings").get("body");
        assertThat(body.get("has_ai_key").asBoolean()).isTrue();
        assertThat(body.get("ai_configured").asBoolean()).isTrue();
        assertThat(body.get("ai_api_key_masked").asText()).isEqualTo("sk-1••••••wxyz");
        assertThat(body.get("ai_base_url").asText()).isEqualTo("https://api.deepseek.com");
        assertThat(body.get("ai_model").asText()).isEqualTo("deepseek-flash");
        assertThat(body.get("ai_provider").asText()).isEqualTo("openai");
        // 掩码不泄漏全量密钥（§9.4）
        assertThat(body.get("ai_api_key_masked").asText()).doesNotContain(AI_KEY);
    }

    @Test
    void dataSourcesListsBuiltinProviders() throws Exception {
        var body = Api.call(port, client, "GET", "/api/settings/data-sources").get("body");
        var builtin = body.get("builtin");
        assertThat(builtin.isArray()).isTrue();
        assertThat(builtin.size()).isEqualTo(2);
        assertThat(builtin.get(0).get("name").asText()).isEqualTo("tickflow");
        assertThat(builtin.get(0).get("datasets").size()).isEqualTo(4);
        assertThat(builtin.get(1).get("name").asText()).isEqualTo("fuyao");
        // 本上下文无 FUYAO_API_KEY：display_name 标注未配置，datasets 仍如实列出能力族
        assertThat(builtin.get(1).get("display_name").asText()).contains("未配置");
        assertThat(builtin.get(1).get("datasets").size()).isEqualTo(9);
        assertThat(body.get("plugins").isArray()).isTrue();
        assertThat(body.get("custom").isArray()).isTrue();
        assertThat(body.get("errors").isArray()).isTrue();
        assertThat(body.has("config_dir")).isTrue();
    }

    @Test
    void analysisMenusEmptyHonestProjection() throws Exception {
        var body = Api.call(port, client, "GET", "/api/analysis-menus").get("body");
        assertThat(body.get("items").isArray()).isTrue();
        assertThat(body.get("items").size()).isEqualTo(0);
        var reorder = Api.call(port, client, "PUT", "/api/analysis-menus/reorder", "[]").get("body");
        assertThat(reorder.get("ok").asBoolean()).isTrue();
    }

    @Test
    void aiStatusReflectsConfiguredState() throws Exception {
        var body = Api.call(port, client, "GET", "/api/strategies/ai/status").get("body");
        assertThat(body.get("configured").asBoolean()).isTrue();
        assertThat(body.get("has_key").asBoolean()).isTrue();
        assertThat(body.get("has_model").asBoolean()).isTrue();
        assertThat(body.get("provider").asText()).isEqualTo("openai");
    }
}
