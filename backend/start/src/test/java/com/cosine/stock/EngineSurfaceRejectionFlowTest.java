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
 * M100：vendor v0.4.1 新三族（engine-jobs / chart-indicators / engine-licenses）
 * 的**如实拒绝**契约。
 *
 * <p>这三族是上游引入的引擎层子系统（研究作业编排 / 表达式指标引擎 / 授权与
 * 扩展包），依赖独立引擎进程 + license 体系，本仓无对应执行面。本批做的是
 * 「让 vendor 页面打开时看到诚实的未接入提示，而不是满屏 404」——比让页面半残好：
 * 用户知道该功能在此部署不存在，不会反复尝试。
 *
 * <p>锁两件：
 * <ol>
 *   <li><b>全部端点存在</b>（不是 404）——路由漏配会让前端把「未接入」误判成
 *       「资源不存在」；</li>
 *   <li><b>拒绝语义是 400 + PANEL-001</b>——与既有面板口径一致（机制未建 ≠ 条目
 *       不存在），且错误文案要说清「未接入」而非空泛错误。</li>
 * </ol>
 *
 * <p>注意 {@code /api/engine-extension-packages} 与既有
 * {@code /api/extension-packages}（页面插件包，已真做）是不同族——上游 v0.4.1
 * 把引擎扩展包独立成 engine-* 前缀。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EngineSurfaceRejectionFlowTest {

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
            return Files.createTempDirectory("engine-surface-data");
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
        client = Api.loginClient(port, "engine_probe");
    }

    /** 断言：端点存在（非 404）+ 语义 400 + PANEL-001 + 文案说清未接入。 */
    private void assertHonestRejection(String c) throws Exception {
        String[] parts = c.split(":", 2);
        var resp = Api.call(port, client, parts[0], parts[1], "{}");
        assertThat(resp.get("status").asInt())
                .as("%s 须存在且如实拒绝（不得 404——前端会误判成资源不存在）", c)
                .isEqualTo(400);
        assertThat(resp.at("/body/errCode").asText()).as("%s 错误码", c).isEqualTo("PANEL-001");
        assertThat(resp.at("/body/errMessage").asText())
                .as("%s 文案须说清未接入", c).contains("未接入");
    }

    /** 研究引擎作业面（22 端点）：全族如实拒绝。 */
    @Test
    void engineJobsSurfaceIsHonestlyRejected() throws Exception {
        for (String c : List.of(
                "GET:/api/engine-jobs/schema",
                "GET:/api/engine-jobs/inputs",
                "GET:/api/engine-jobs/price-views",
                "POST:/api/engine-jobs/inputs/price-variants",
                "POST:/api/engine-jobs/preview",
                "GET:/api/engine-jobs",
                "POST:/api/engine-jobs",
                "GET:/api/engine-jobs/job_1",
                "GET:/api/engine-jobs/job_1/plan",
                "POST:/api/engine-jobs/job_1/cancel",
                "POST:/api/engine-jobs/job_1/retry",
                "GET:/api/engine-jobs/job_1/reports/node_1",
                "GET:/api/engine-jobs/job_1/snapshots/node_1",
                // M105：结果包下载（二进制端点）此前零覆盖——同样是如实拒绝面。
                // 注意它返回 byte[]，拒绝时抛 BizException 仍走统一错误体。
                "GET:/api/engine-jobs/job_1/results/node_1.zip",
                "GET:/api/engine-jobs/schedules/schema",
                "GET:/api/engine-jobs/schedules/calendar-presets",
                "GET:/api/engine-jobs/schedules",
                "POST:/api/engine-jobs/schedules",
                "GET:/api/engine-jobs/schedules/sched_1",
                "GET:/api/engine-jobs/schedules/sched_1/calendar",
                "POST:/api/engine-jobs/schedules/sched_1/enabled",
                "GET:/api/engine-jobs/schedules/sched_1/deliveries")) {
            assertHonestRejection(c);
        }
    }

    /** 自定义图表指标面（6 端点）：表达式引擎未建 → 如实拒绝。 */
    @Test
    void chartIndicatorsSurfaceIsHonestlyRejected() throws Exception {
        for (String c : List.of(
                "GET:/api/chart-indicators/library",
                "PUT:/api/chart-indicators/library",
                "POST:/api/chart-indicators/compile",
                "POST:/api/chart-indicators/evaluate",
                "POST:/api/chart-indicators/export",
                "POST:/api/chart-indicators/import")) {
            assertHonestRejection(c);
        }
    }

    /** 引擎授权与扩展包（7 端点）：无引擎则无授权对象 → 如实拒绝。 */
    @Test
    void engineLicenseSurfaceIsHonestlyRejected() throws Exception {
        for (String c : List.of(
                "GET:/api/engine-licenses",
                "POST:/api/engine-licenses/identity",
                "GET:/api/engine-extension-packages",
                "POST:/api/engine-extension-packages/stage",
                "POST:/api/engine-extension-packages/abc123/license",
                "POST:/api/engine-extension-packages/abc123/switch",
                "POST:/api/engine-extension-packages/pro-dynamic/uninstall")) {
            assertHonestRejection(c);
        }
    }

    /**
     * 扩展运行时泛型路由（M154：上游 ExtCollector/Page Pack 扩展引擎族）——
     * 同口径如实拒绝。vendor {@code extensionRequest} 把
     * {@code /api/extensions/<id>/<path>} 打到后端扩展注册表；本仓无扩展引擎
     * 执行面 → 泛型 400 + PANEL-001，不落 404（防扩展/页面反复试探）。
     */
    @Test
    void extensionsRuntimeSurfaceIsHonestlyRejected() throws Exception {
        for (String c : List.of(
                "GET:/api/extensions/auction-scan/collectors",
                "POST:/api/extensions/auction-scan/scan",
                "GET:/api/extensions/some-pack")) {
            assertHonestRejection(c);
        }
    }

    /**
     * 三族都是认证面（不在公共 GET 白名单）——游客打须 401。
     * 这条防的是「为了省事把新面加进 permitAll」。
     */
    @Test
    void engineSurfacesRequireAuthentication() throws Exception {
        for (String c : List.of(
                "GET:/api/engine-jobs",
                "GET:/api/chart-indicators/library",
                "GET:/api/engine-licenses",
                "GET:/api/extensions/auction-scan/scan")) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, Api.newClient(), parts[0], parts[1]);
            assertThat(resp.get("status").asInt()).as("guest %s 应 401", c).isEqualTo(401);
        }
    }
}
