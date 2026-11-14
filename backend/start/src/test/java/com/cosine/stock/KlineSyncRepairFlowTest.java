package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * KLINE-501 ×2 撤面 FlowTest（.scratch/kline-repair/）：
 * <ul>
 *   <li>POST /api/kline/sync —— 按标的按需回补日线（WireMock 假 TickFlow period=1d），
 *       响应 {symbol, rows_written}，落盘经 GET /api/kline/daily 回读；days 越界 400；</li>
 *   <li>POST /api/kline/repair_minute_gaps —— 体形状校验族（上游 400 文案逐字）、
 *       ETF 拒补、定向 targets 与 legacy symbols 两形态任务化执行
 *       （{status:"started", job_id} → /api/pipeline/jobs/{id} 轮询至终态 →
 *       分钟分区落盘经 GET /api/kline/minute 回读 source=local）。</li>
 * </ul>
 * tier=pro（kline.minute.batch 付费能力在档）；任务线程为虚拟线程异步，轮询等待终态。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class KlineSyncRepairFlowTest {

    static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    static final LocalDate DAY = LocalDate.of(2026, 1, 8);

    static final WireMockServer tickflow = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        tickflow.start();
    }

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("kline-repair-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.tickflow.base-url", tickflow::baseUrl);
        // starter 档无 kline.minute.batch；pro 档日K/分钟K双能力在档
        registry.add("app.data.tickflow.tier", () -> "pro");
        registry.add("app.poll.trading-hours-gate", () -> "false");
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
    void stubUpstreamAndLogin() throws Exception {
        long day1 = DAY.atStartOfDay(CN).toInstant().toEpochMilli();
        long day2 = DAY.plusDays(1).atStartOfDay(CN).toInstant().toEpochMilli();
        long m1 = DAY.atTime(9, 31).atZone(CN).toInstant().toEpochMilli();
        long m2 = DAY.atTime(9, 32).atZone(CN).toInstant().toEpochMilli();
        long m3 = DAY.atTime(9, 33).atZone(CN).toInstant().toEpochMilli();

        // 日K（period=1d）：600519.SH 两根
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .withQueryParam("period", equalTo("1d"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"message\":\"ok\",\"data\":{\"600519.SH\":{"
                                + "\"timestamp\":[" + day1 + "," + day2 + "],"
                                + "\"open\":[1500.0,1510.0],\"high\":[1520.0,1530.0],"
                                + "\"low\":[1490.0,1500.0],\"close\":[1510.0,1525.0],"
                                + "\"volume\":[100000.0,110000.0],\"amount\":[1.5e9,1.6e9]}}}")));

        // 分钟K（period=1m）：两标的各 3 根（09:31-09:33）；补拉按 (date, symbols) 批量合批
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .withQueryParam("period", equalTo("1m"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"message\":\"ok\",\"data\":{"
                                + "\"600519.SH\":{\"timestamp\":[" + m1 + "," + m2 + "," + m3 + "],"
                                + "\"open\":[1480.0,1481.0,1482.0],\"high\":[1481.0,1482.0,1483.0],"
                                + "\"low\":[1479.0,1480.0,1481.0],\"close\":[1480.5,1481.5,1482.5],"
                                + "\"volume\":[1200.0,1300.0,1400.0],\"amount\":[1.7e6,1.8e6,1.9e6]},"
                                + "\"000001.SZ\":{\"timestamp\":[" + m1 + "," + m2 + "," + m3 + "],"
                                + "\"open\":[10.1,10.2,10.3],\"high\":[10.2,10.3,10.4],"
                                + "\"low\":[10.0,10.1,10.2],\"close\":[10.15,10.25,10.35],"
                                + "\"volume\":[90000.0,91000.0,92000.0],\"amount\":[9.1e5,9.2e5,9.3e5]}}}")));

        client = Api.loginClient(port, "klinesync");
    }

    @Test
    @Order(1)
    void syncDailyBackfillsFromTickflow() throws Exception {
        var resp = Api.call(port, client, "POST", "/api/kline/sync?symbol=600519.SH&days=10");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.get("body").get("symbol").asText()).isEqualTo("600519.SH");
        assertThat(resp.get("body").get("rows_written").asInt()).isEqualTo(2);

        // 落盘回读（GET /api/kline/daily 走本地 Parquet）
        var daily = Api.call(port, client, "GET", "/api/kline/daily?symbol=600519.SH&days=10");
        assertThat(daily.get("status").asInt()).isEqualTo(200);
        assertThat(daily.get("body").get("rows").size()).isEqualTo(2);
        assertThat(daily.get("body").at("/rows/0/date").asText()).isEqualTo(DAY.toString());
        assertThat(daily.get("body").at("/rows/0/close").asDouble()).isEqualTo(1510.0);
    }

    @Test
    @Order(2)
    void syncDailyRejectsOutOfRangeDays() throws Exception {
        assertThat(Api.call(port, client, "POST", "/api/kline/sync?symbol=600519.SH&days=5")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/kline/sync?symbol=600519.SH&days=2001")
                .get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(3)
    void repairBodyValidationMatchesUpstreamMessages() throws Exception {
        // 无体 → legacy symbols 缺失
        var none = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps", "");
        assertThat(none.get("status").asInt()).isEqualTo(400);
        assertThat(none.get("body").get("detail").asText())
                .contains("symbols 必须是 1 至 2000 只标的的列表");

        // targets 空数组 / targets 与 symbols 并传
        for (String body : new String[]{"{\"targets\":[]}",
                "{\"targets\":[{\"symbol\":\"600519.SH\",\"date\":\"2026-01-08\"}],\"symbols\":[\"600519.SH\"]}"}) {
            var resp = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps", body);
            assertThat(resp.get("status").asInt()).isEqualTo(400);
            assertThat(resp.get("body").get("detail").asText())
                    .contains("targets 必须单独传入 1 至 2000 条缺口");
        }

        // 未来日期 / 非法日期 / 空白标的
        var future = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps",
                "{\"targets\":[{\"symbol\":\"600519.SH\",\"date\":\"2099-01-01\"}]}");
        assertThat(future.get("body").get("detail").asText())
                .contains("缺口日期必须为 YYYY-MM-DD 且不能在未来");
        var badDate = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps",
                "{\"targets\":[{\"symbol\":\"600519.SH\",\"date\":\"2026/01/08\"}]}");
        assertThat(badDate.get("body").get("detail").asText()).contains("缺口日期必须为 YYYY-MM-DD");
        var blankSymbol = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps",
                "{\"targets\":[{\"symbol\":\" \",\"date\":\"2026-01-08\"}]}");
        assertThat(blankSymbol.get("body").get("detail").asText()).contains("缺口必须包含有效标的代码");

        // symbols 族：空数组 / 非字符串元素
        var emptySymbols = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps", "{\"symbols\":[]}");
        assertThat(emptySymbols.get("body").get("detail").asText())
                .contains("symbols 必须是 1 至 2000 只标的的列表");
        var nonString = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps", "{\"symbols\":[123]}");
        assertThat(nonString.get("body").get("detail").asText()).contains("标的代码必须是非空字符串");
    }

    @Test
    @Order(4)
    void repairRejectsNonStockSymbols() throws Exception {
        // ETF（51 前缀 + .SH/.SZ）→ 仅股票拒面（instruments 目录空，前缀规则兜底）
        var etf = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps",
                "{\"symbols\":[\"510300.SH\"]}");
        assertThat(etf.get("status").asInt()).isEqualTo(400);
        assertThat(etf.get("body").get("detail").asText())
                .contains("分钟缺口补拉仅支持股票, ETF 和指数请使用各自的数据入口");
    }

    @Test
    @Order(5)
    void repairTargetedGapRunsJobAndFillsMinutePartition() throws Exception {
        var start = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps",
                "{\"targets\":[{\"symbol\":\"600519.SH\",\"date\":\"" + DAY + "\"}]}");
        assertThat(start.get("status").asInt()).isEqualTo(200);
        assertThat(start.get("body").get("status").asText()).isEqualTo("started");
        String jobId = start.get("body").get("job_id").asText();
        assertThat(jobId).isNotBlank();

        var job = awaitTerminalJob(jobId);
        assertThat(job.get("status").asText()).isEqualTo("succeeded");
        assertThat(job.get("error").isNull()).isTrue();

        // 分钟分区落盘回读（本地优先，不回源）
        var minute = Api.call(port, client, "GET",
                "/api/kline/minute?symbol=600519.SH&date=" + DAY);
        assertThat(minute.get("body").get("source").asText()).isEqualTo("local");
        assertThat(minute.get("body").get("rows").size()).isEqualTo(3);
        assertThat(minute.get("body").at("/rows/0/datetime").asText()).isEqualTo(DAY + " 09:31");
    }

    @Test
    @Order(6)
    void repairLegacySymbolsWindowRunsJob() throws Exception {
        var start = Api.call(port, client, "POST", "/api/kline/repair_minute_gaps",
                "{\"symbols\":[\"000001.SZ\"]}");
        assertThat(start.get("status").asInt()).isEqualTo(200);
        assertThat(start.get("body").get("status").asText()).isEqualTo("started");

        var job = awaitTerminalJob(start.get("body").get("job_id").asText());
        assertThat(job.get("status").asText()).isEqualTo("succeeded");

        var minute = Api.call(port, client, "GET",
                "/api/kline/minute?symbol=000001.SZ&date=" + DAY);
        assertThat(minute.get("body").get("source").asText()).isEqualTo("local");
        assertThat(minute.get("body").get("rows").size()).isEqualTo(3);
    }

    // ── helpers ──

    /** 轮询补拉任务至终态（虚拟线程异步执行；30s 上限）。 */
    private JsonNode awaitTerminalJob(String jobId) throws Exception {
        for (int i = 0; i < 60; i++) {
            var resp = Api.call(port, client, "GET", "/api/pipeline/jobs/" + jobId);
            if (resp.get("status").asInt() == 200) {
                var body = resp.get("body");
                String status = body.get("status").asText();
                if ("succeeded".equals(status) || "failed".equals(status)) {
                    return body;
                }
            }
            Thread.sleep(500);
        }
        throw new AssertionError("repair job " + jobId + " not terminal in 30s");
    }
}
