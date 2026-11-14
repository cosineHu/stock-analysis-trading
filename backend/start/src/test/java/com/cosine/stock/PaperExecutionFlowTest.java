package com.cosine.stock;

import com.cosine.stock.app.paper.PaperAccountStore;
import com.cosine.stock.app.paper.PaperExecutionTickExe;
import com.cosine.stock.testsupport.Api;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 执行通道 FlowTest（票05；5 路由契约 + 绑定往返 + 日闸诚实 waiting）。
 * tick 经由 bean 直调（调度器 15s 自转，直调可控时序）；风控面在 app 层
 * 单测覆盖（阈值表/新鲜度），此处不注入实时快照。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@Testcontainers
class PaperExecutionFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("paperexec-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("AI_API_KEY", () -> "");
        registry.add("AI_BASE_URL", () -> "");
        registry.add("AI_MODEL_NAME", () -> "test-model");
        registry.add("agentscope.openai.model-name", () -> "test-model");
        registry.add("agentscope.openai.api-key", () -> "test-key");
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

    @Autowired
    PaperExecutionTickExe tickExe;

    @Autowired
    PaperAccountStore paperAccounts;

    String strategyId;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "apaperexec");
    }

    @Test
    @Order(1)
    void bindingsEmptyAndStateNullBeforeBind() throws Exception {
        var bindings = Api.call(port, client, "GET", "/api/custom/paper-execution/bindings");
        assertThat(bindings.get("status").asInt()).isEqualTo(200);
        assertThat(bindings.at("/body/bindings").isArray()).isTrue();
        var state = Api.call(port, client, "GET", "/api/custom/paper-execution/state");
        assertThat(state.get("status").asInt()).isEqualTo(200);
        assertThat(state.at("/body/binding").isNull()).isTrue();
    }

    @Test
    @Order(2)
    void previewBindRoundTripWithFrozenSnapshot() throws Exception {
        // 账户 + 策略目录
        Api.call(port, client, "POST", "/api/paper/account", "{\"initial_cash\":1000000}");
        var catalog = Api.call(port, client, "GET", "/api/screener/strategies");
        assertThat(catalog.get("status").asInt()).isEqualTo(200);
        strategyId = catalog.at("/body/presets/0/id").asText();
        assertThat(strategyId).isNotBlank();

        var preview = Api.call(port, client, "POST",
                "/api/custom/paper-execution/preview",
                "{\"strategy_id\":\"" + strategyId + "\"}");
        assertThat(preview.get("status").asInt()).isEqualTo(200);
        String revision = preview.at("/body/revision").asText();
        assertThat(revision).hasSize(64);
        var snapshot = preview.at("/body/snapshot");
        assertThat(snapshot.get("strategy_id").asText()).isEqualTo(strategyId);
        assertThat(snapshot.get("asset_type").asText()).isEqualTo("stock");
        assertThat(snapshot.get("entry_fill").asText()).isEqualTo("open_t+1");
        assertThat(snapshot.get("exit_fill").asText()).isEqualTo("open_t+1");
        assertThat(snapshot.get("max_positions").asInt()).isEqualTo(10);
        assertThat(snapshot.at("/fees/commission_pct").asDouble()).isEqualTo(0.00025);
        assertThat(preview.at("/body/differences").size()).isEqualTo(5);
        // stale revision → 409
        var stale = Api.call(port, client, "PUT",
                "/api/custom/paper-execution/binding",
                "{\"source\":{\"strategy_id\":\"" + strategyId + "\"},\"revision\":\"" + "0".repeat(64) + "\"}");
        assertThat(stale.get("status").asInt()).isEqualTo(409);
        assertThat(stale.at("/body/errCode").asText()).isEqualTo("PAPER-EXEC-409");
        // 正常绑定
        var bound = Api.call(port, client, "PUT",
                "/api/custom/paper-execution/binding",
                "{\"source\":{\"strategy_id\":\"" + strategyId + "\"},\"revision\":\"" + revision + "\"}");
        assertThat(bound.get("status").asInt()).isEqualTo(200);
        assertThat(bound.at("/body/binding/status").asText()).isEqualTo("waiting");
        assertThat(bound.at("/body/binding/enabled").asBoolean()).isTrue();
        assertThat(bound.at("/body/binding/differences").size()).isEqualTo(5);
        // 三选一：strategy_id + config 双给 → 409
        var dual = Api.call(port, client, "POST",
                "/api/custom/paper-execution/preview",
                "{\"strategy_id\":\"" + strategyId + "\",\"config\":{\"strategy_id\":\"" + strategyId + "\"}}");
        assertThat(dual.get("status").asInt()).isEqualTo(409);
        // bindings 出现一行
        var bindings = Api.call(port, client, "GET", "/api/custom/paper-execution/bindings");
        assertThat(bindings.at("/body/bindings/0/account").asText()).isEqualTo("default");
    }

    @Test
    @Order(3)
    void tickStaysWaitingWithoutEnrichedDataAndNeverBlocks() throws Exception {
        // 无请求直调 tick bean（时序可控）；无 enriched 分区 + 无快照 → 日闸 waiting
        // （若测试时刻 <15:05 → 「等待交易日收盘确认」；两者都不产生订单、不 blocked）
        tickExe.tick();
        var state = Api.call(port, client, "GET", "/api/custom/paper-execution/state");
        var binding = state.at("/body/binding");
        assertThat(binding.isNull()).isFalse();
        assertThat(binding.get("status").asText()).isEqualTo("waiting");
        assertThat(binding.get("message").asText()).isNotBlank();
        assertThat(binding.get("enabled").asBoolean()).isTrue();
        // last_bar 未写（不回放历史信号）
        assertThat(binding.get("last_bar").isNull()).isTrue();
    }

    @Test
    @Order(4)
    void enableToggleAndEscapedAccountRejected() throws Exception {
        var disabled = Api.call(port, client, "POST",
                "/api/custom/paper-execution/enabled", "{\"enabled\":false}");
        assertThat(disabled.get("status").asInt()).isEqualTo(200);
        assertThat(disabled.at("/body/binding/status").asText()).isEqualTo("paused");
        var resumed = Api.call(port, client, "POST",
                "/api/custom/paper-execution/enabled", "{\"enabled\":true}");
        assertThat(resumed.at("/body/binding/status").asText()).isEqualTo("waiting");
        // 账户 id 形态非法 → 409（上游 _acc ValueError 同语义）
        var bad = Api.call(port, client, "GET",
                "/api/custom/paper-execution/state?account=../bad");
        assertThat(bad.get("status").asInt()).isEqualTo(409);
    }
}
