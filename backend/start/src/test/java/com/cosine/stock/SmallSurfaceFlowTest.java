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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 三族「小而独立」的端点：任务注册表 / 升级保护 / 盘中数据版本。
 *
 * <p>三者共同点是**前端都对失败有完整降级分支**，所以这里的重点是确认
 * 「后端给的是真话」而不是「后端勉强能回 200」：
 * <ul>
 *   <li>任务注册表：PUT/GET 幂等往返，前端靠倒序取首条 running 接回长任务；</li>
 *   <li>升级保护：本仓确实没有发行包清单 → {@code enabled:false} 是如实投影，
 *       前端会显示「请用 Git 管理改动」而不是弹一堆点了报错的按钮；</li>
 *   <li>数据版本：只回**存在**的数据目录版本，没有数据就不给该键（不编造版本号）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class SmallSurfaceFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("small-surface");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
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
        client = Api.loginClient(port, "asmall");
    }

    /** 任务注册表：上报 → 倒序读出 → 终态覆盖同一条（不回零）。 */
    @Test
    void taskRegistryUpsertIsIdempotentAndNewestFirst() throws Exception {
        var first = Api.call(port, client, "PUT", "/api/task-registry/backtest:abc", """
                {"kind":"backtest","status":"running","label":"回测 A","payload":{"symbol":"600000.SH"}}
                """);
        assertThat(first.get("status").asInt()).isEqualTo(200);
        assertThat(first.at("/body/status").asText()).isEqualTo("running");

        // 终态上报同一 id → 仍只有一条，status 变 done
        Api.call(port, client, "PUT", "/api/task-registry/backtest:abc", """
                {"kind":"backtest","status":"done","label":"回测 A","payload":{"symbol":"600000.SH"}}
                """);
        var list = Api.call(port, client, "GET", "/api/task-registry?kind=backtest").get("body");
        assertThat(list.get("items").size()).as("同 id 幂等").isEqualTo(1);
        assertThat(list.at("/items/0/status").asText()).isEqualTo("done");
        assertThat(list.at("/items/0/payload/symbol").asText()).as("payload 用于接回任务")
                .isEqualTo("600000.SH");

        // 未知 id → 404（前端 catch 后降级，不崩）
        assertThat(Api.call(port, client, "GET", "/api/task-registry/nope")
                .get("status").asInt()).isEqualTo(404);
    }

    /**
     * 升级保护：本仓无发行包清单 → 如实 enabled:false，三个动作端点语义拒绝。
     *
     * <p>不能回 enabled:true 空清单——那会让设置页展开一堆按钮，点了全报错。
     */
    @Test
    void upgradeGuardReportsNotApplicable() throws Exception {
        var status = Api.call(port, client, "GET", "/api/upgrade-guard/status").get("body");
        assertThat(status.get("enabled").asBoolean()).isFalse();
        assertThat(status.get("reason").asText()).as("必须说明为什么不可用").isNotBlank();
        assertThat(status.get("pending_report").isNull()).isTrue();

        for (String action : new String[]{"scan", "restore", "dismiss-report"}) {
            var resp = Api.call(port, client, "POST", "/api/upgrade-guard/" + action, "{}");
            assertThat(resp.get("status").asInt())
                    .as("%s 应语义 400（非 404、非假 ok）", action).isEqualTo(400);
            assertThat(resp.at("/body/message").asText()).isNotBlank();
        }
    }

    /**
     * 数据版本：目录不存在时**不给该键**（不编造版本号）；建目录后给真 mtime。
     *
     * <p>前端只在版本变化时失效缓存——编一个恒定或随机值都会导致「该刷新的不刷新」
     * 或「每次轮询全量刷新」。
     */
    @Test
    void dataVersionsOnlyReportsExistingData() throws Exception {
        var empty = Api.call(port, client, "GET", "/api/intraday/data-versions").get("body");
        assertThat(empty.get("versions").has("daily")).as("无 kline_daily 目录 → 不给该键").isFalse();

        // 建目录后应出现 daily 版本（真实 mtime）
        Files.createDirectories(dataDir.resolve("kline_daily"));
        var present = Api.call(port, client, "GET", "/api/intraday/data-versions").get("body");
        assertThat(present.get("versions").has("daily")).isTrue();
        assertThat(present.at("/versions/daily").asText()).matches("\\d+");
        assertThat(present.get("versions").has("minute")).as("minute 目录仍不存在").isFalse();
    }
}
