package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M93b：策略写面 / 任务注册表 / 剩余拒绝面（补齐最后 13 条零覆盖）。
 *
 * <p>只测**不产生持久副作用**的面：
 * <ul>
 *   <li>策略写面三件（ai/code/composite save）——本部署未接 Python 运行时，
 *       一律 400 + STRATEGY-BUILD-001（不是 500、不是静默成功）；</li>
 *   <li>strategies/run 缺必填 → 400 + STRATEGY-002；</li>
 *   <li>strategies/{id}/publish 真做（幂等发布标记）→ 200 + ok；</li>
 *   <li>task-registry PUT/DELETE 往返（内存注册表，测后自清）；</li>
 *   <li>guardian runs/{id}/events 未知 id → 404 + GUARDIAN-NF；</li>
 *   <li>mining/config PATCH 空体 → 400 + MINING-001；</li>
 *   <li>settings/datasources/{name} DELETE → 400（未建面语义拒绝）；</li>
 *   <li>limit-ladder-monitor/run GET → 只读未启用态（<b>不触发执行</b>）。</li>
 * </ul>
 *
 * <p><b>刻意不测</b>：{@code POST /api/strategies/run-all} 与
 * {@code POST /api/backtest/guardian/run} —— 前者真跑全部策略（数十次筛选扫描），
 * 后者真创建守护 run。这两个在 e2e 与各自的 FlowTest 里已有覆盖，此处重复触发
 * 只会拖长测试且制造无意义数据。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StrategyWriteSurfaceFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("strategy-write-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toString());
    }

    @LocalServerPort
    int port;

    HttpClient client;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "sw_probe");
    }

    /**
     * 策略代码构建面：本部署未接 Python 运行时 → 三个 save 端点一律
     * 400 + STRATEGY-BUILD-001。**不得静默成功**（存下代码但没有执行面，
     * 等于给用户一个假的「已保存」）。
     */
    @Test
    void strategyBuildSavesAreHonestlyRejected() throws Exception {
        for (String c : List.of(
                "POST:/api/strategies/ai/save",
                "POST:/api/strategies/code/save",
                "POST:/api/strategies/composite/save")) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, client, parts[0], parts[1], "{}");
            assertThat(resp.get("status").asInt()).as("%s 应 400", c).isEqualTo(400);
            assertThat(resp.at("/body/errCode").asText())
                    .as("%s 错误码", c).isEqualTo("STRATEGY-BUILD-001");
            assertThat(resp.at("/body/errMessage").asText())
                    .as("%s 须说明未接入原因", c).isNotBlank();
        }
    }

    /** strategies/run 缺 strategy_id → 400 + STRATEGY-002（fail-closed，非 NPE 500）。 */
    @Test
    void strategyRunRequiresStrategyId() throws Exception {
        var resp = Api.call(port, client, "POST", "/api/strategies/run", "{}");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("STRATEGY-002");
    }

    /** strategies/{id}/publish：内置策略可发布（幂等标记），回 {ok, strategy_id}。 */
    @Test
    void strategyPublishIsIdempotent() throws Exception {
        var first = Api.call(port, client, "POST", "/api/strategies/ma_golden_cross/publish", "{}");
        assertThat(first.get("status").asInt()).isEqualTo(200);
        assertThat(first.at("/body/ok").asBoolean()).isTrue();
        assertThat(first.at("/body/strategy_id").asText()).isEqualTo("ma_golden_cross");
        // 再发一次仍 200（幂等，不报冲突）
        var second = Api.call(port, client, "POST", "/api/strategies/ma_golden_cross/publish", "{}");
        assertThat(second.get("status").asInt()).isEqualTo(200);
        assertThat(second.at("/body/ok").asBoolean()).isTrue();
    }

    /** task-registry：PUT 建、GET 读、DELETE 删的往返（内存表，探针 id 用后即清）。 */
    @Test
    void taskRegistryUpsertAndDeleteRoundTrip() throws Exception {
        String id = "m93_probe_task";
        var put = Api.call(port, client, "PUT", "/api/task-registry/" + id,
                "{\"kind\":\"probe\",\"label\":\"M93 探针\"}");
        assertThat(put.get("status").asInt()).isEqualTo(200);
        assertThat(put.at("/body/id").asText()).isEqualTo(id);
        assertThat(put.at("/body/kind").asText()).isEqualTo("probe");
        assertThat(put.at("/body/status").asText()).isNotBlank();

        var get = Api.call(port, client, "GET", "/api/task-registry/" + id);
        assertThat(get.get("status").asInt()).isEqualTo(200);
        assertThat(get.at("/body/id").asText()).isEqualTo(id);

        var del = Api.call(port, client, "DELETE", "/api/task-registry/" + id);
        assertThat(del.get("status").asInt()).isEqualTo(200);
        assertThat(del.at("/body/deleted").asBoolean()).isTrue();

        // 删后 GET → 404（诚实定位）
        assertThat(Api.call(port, client, "GET", "/api/task-registry/" + id)
                .get("status").asInt()).isEqualTo(404);
    }

    /** guardian runs/{id}/events：未知 run → 404 + GUARDIAN-NF（不虚报空事件流）。 */
    @Test
    void guardianEventsOfUnknownRunIsHonest404() throws Exception {
        var resp = Api.call(port, client, "GET",
                "/api/backtest/guardian/runs/no_such_run/events");
        assertThat(resp.get("status").asInt()).isEqualTo(404);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("GUARDIAN-NF");
    }

    /** mining/config PATCH 空体 → 400 + MINING-001（至少一项调度配置字段）。 */
    @Test
    void miningConfigPatchRequiresAtLeastOneField() throws Exception {
        var resp = Api.call(port, client, "PATCH", "/api/backtest/mining/config", "{}");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("MINING-001");
    }

    /** settings/datasources/{name} DELETE：自定义源面未建 → 400（语义拒绝）。 */
    @Test
    void customDataSourceDeleteIsSemanticRejection() throws Exception {
        var resp = Api.call(port, client, "DELETE", "/api/settings/datasources/demo");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
        assertThat(resp.get("body").toString()).doesNotContain("\"trace\"");
    }

    /**
     * limit-ladder-monitor/run 的 **GET** 是只读兜底：只报未启用态，
     * <b>不触发执行</b>（真实动作是 POST）。回 {ok:false, count:0, msg}。
     */
    @Test
    void ladderMonitorRunGetIsReadOnlyNotEnabled() throws Exception {
        var resp = Api.call(port, client, "GET",
                "/api/settings/preferences/limit-ladder-monitor/run");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/ok").asBoolean()).as("未启用态，不得报 ok:true").isFalse();
        assertThat(resp.at("/body/count").asInt()).isZero();
        assertThat(resp.at("/body/msg").asText()).isNotBlank();
    }
}
