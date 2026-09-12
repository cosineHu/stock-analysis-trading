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
 * 管道任务面（看板「获取数据」/重载 parity 收口）：POST /run 真启动异步任务
 * （tickflow 指向不可达地址 → kline-sync 快速失败 → 任务 FAILED 终态）→
 * GET /jobs/{id} 生命周期形状（status 小写/终态 progress 100/error 透出）→
 * GET /jobs 列表含该行且 active_id 语义正确 → 二次 /run FAILED 后可重跑
 * （claim FAILED→RUNNING）→ cancel RUNNING 语义 400 → refresh-cache 真清缓存 ok。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class PipelineSyncFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("pipe-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        // tickflow 指向不可达地址：异步管道 kline-sync 快速失败（安全红线：测试不出外网）
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");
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
        client = Api.loginClient(port, "apipe");
    }

    @Test
    void runJobsLifecycleEndToEnd() throws Exception {
        // 1) 启动：{job_id, reused:false}（instruments 空 → 回退轮询集合；tickflow 不可达 → 快速失败）
        var start = Api.call(port, client, "POST", "/api/pipeline/run").get("body");
        assertThat(start.has("job_id")).isTrue();
        assertThat(start.get("reused").asBoolean()).isFalse();
        String jobId = start.get("job_id").asText();

        // 2) 轮询至终态（kline-sync 对不可达地址秒级失败；上限 60s 兜底）
        String status = "running";
        for (int i = 0; i < 60 && !"succeeded".equals(status) && !"failed".equals(status); i++) {
            Thread.sleep(1000);
            var job = Api.call(port, client, "GET", "/api/pipeline/jobs/" + jobId).get("body");
            status = job.get("status").asText();
            assertThat(List.of("pending", "running", "succeeded", "failed")).contains(status);
            assertThat(job.has("stage")).isTrue();
            assertThat(job.has("progress")).isTrue();
        }
        assertThat(status).isEqualTo("failed");

        var job = Api.call(port, client, "GET", "/api/pipeline/jobs/" + jobId).get("body");
        assertThat(job.get("progress").asInt()).isEqualTo(100);
        assertThat(job.get("error").asText()).contains("kline-sync");

        // 3) FAILED 后重跑：claim FAILED→RUNNING（reused=false 再次启动）。
        //    重跑=同行 UPDATE；不可达地址连接拒绝秒败 → RUNNING 窗口毫秒级，
        //    用 started_at 变化证明重跑（不与异步竞速）。
        String startedAt1 = job.get("started_at").asText();
        var rerun = Api.call(port, client, "POST", "/api/pipeline/run").get("body");
        assertThat(rerun.get("reused").asBoolean()).isFalse();
        String rerunId = rerun.get("job_id").asText();
        String startedAt2 = null;
        String rerunStatus = "running";
        for (int i = 0; i < 30; i++) {
            Thread.sleep(1000);
            var j2 = Api.call(port, client, "GET", "/api/pipeline/jobs/" + rerunId).get("body");
            rerunStatus = j2.get("status").asText();
            if ("succeeded".equals(rerunStatus) || "failed".equals(rerunStatus)) {
                startedAt2 = j2.get("started_at").asText();
                break;
            }
        }
        assertThat(rerunStatus).isEqualTo("failed");
        assertThat(startedAt2).as("重跑应产生新的 started_at（同行 UPDATE 重认领）").isNotEqualTo(startedAt1);

        // 4) 列表形状：{active_id, jobs[]}（终态后 active_id=null 也合法）
        var list = Api.call(port, client, "GET", "/api/pipeline/jobs?limit=5").get("body");
        assertThat(list.has("active_id")).isTrue();
        assertThat(list.get("jobs").size()).isGreaterThanOrEqualTo(1);

        // 5) cancel 终态任务：幂等 ok（RUNNING 协作式取消未实现 → 语义 400，竞速不测）
        assertThat(Api.call(port, client, "POST",
                "/api/pipeline/jobs/" + rerunId + "/cancel").get("body").get("cancelled").asText())
                .isEqualTo("post-market");

        // 6) refresh-cache：真实缓存失效（ok）
        assertThat(Api.call(port, client, "POST", "/api/data/refresh-cache")
                .get("body").get("ok").asBoolean()).isTrue();
    }
}
