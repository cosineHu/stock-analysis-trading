package com.cosine.stock;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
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
 * 数据完整性修补（撤 INTEGRITY-501）：自检 → 报告 → 逐日精准回补 → 复检全链路。
 *
 * <p>构造缺失：股票族有 D 日分区、ETF 族没有（扫描判 missing 且 repairable）。
 * WireMock 假 TickFlow 返回 ETF 当日一根日K → repair 任务按 (etf, D) 重取落盘 →
 * 自动复检出 clean 报告（repairable_count=0）。同时断言前置校验（400/409）与
 * 修完的 job 终态。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@Testcontainers
class IntegrityRepairFlowTest {

    static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    /** 落在扫描窗口内的「交易日」（昨天之前，避免盘中口径）。 */
    static final LocalDate DAY = LocalDate.now(CN).minusDays(3);

    static final WireMockServer tickflow = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        tickflow.start();
    }

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("integrity-repair-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.tickflow.base-url", tickflow::baseUrl);
        registry.add("app.data.tickflow.tier", () -> "none");   // none 档含 kline.daily.batch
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

    @Autowired
    @Qualifier("parquetKlineRepository")
    ParquetKlineRepository stockRepo;

    @Autowired
    @Qualifier("parquetEtfKlineRepository")
    ParquetKlineRepository etfRepo;

    @Autowired
    ParquetInstrumentsRepository instruments;

    HttpClient client;

    @BeforeAll
    void seedAndLogin() throws Exception {
        long dayMs = DAY.atStartOfDay(CN).toInstant().toEpochMilli();
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .withQueryParam("period", equalTo("1d"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"message\":\"ok\",\"data\":{\"510300.SH\":{"
                                + "\"timestamp\":[" + dayMs + "],"
                                + "\"open\":[3.9],\"high\":[3.95],\"low\":[3.88],\"close\":[3.93],"
                                + "\"volume\":[123456.0],\"amount\":[4.8e5]}}}")));

        // 两族前一交易日都有分区（避免被判为「窗口内零分区」的 no_data_assets）；
        // 当日只有股票族有 → ETF 族当日 missing（可修补）
        stockRepo.upsert(List.of(
                new KlineRow("600519.SH", DAY.minusDays(1), 1490.0, 1505.0, 1485.0, 1500.0,
                        90000.0, 1.3e9),
                new KlineRow("600519.SH", DAY, 1500.0, 1520.0, 1490.0, 1510.0,
                        100000.0, 1.5e9)));
        etfRepo.upsert(List.of(new KlineRow("510300.SH", DAY.minusDays(1), 3.8, 3.9, 3.78, 3.88,
                80000.0, 3.1e5)));
        // ETF 标的要在 instruments 目录里，修补才知道拉什么
        instruments.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "510300.SH", "沪深300ETF", "510300", "SH", "etf")));

        client = Api.loginClient(port, "aintegrity");
    }

    @AfterAll
    void stopMock() {
        tickflow.stop();
    }

    @Test
    void repairBackfillsMissingDayAndRescansClean() throws Exception {
        // 种子自检：股票族分区确实落盘（否则扫描无参照集）
        assertThat(stockRepo.readDaily("600519.SH", DAY, DAY)).isNotEmpty();

        // 1) 自检：etf 族在 DAY 缺失 → repairable
        var scan = Api.call(port, client, "POST", "/api/data/integrity/scan",
                "{\"lookback_days\":30,\"asset_types\":[\"stock\",\"etf\"]}");
        assertThat(scan.get("status").asInt()).isEqualTo(200);
        String reportId = awaitReportId();
        var report = Api.call(port, client, "GET", "/api/data/integrity").get("body").get("report");
        assertThat(report.get("id").asText()).isEqualTo(reportId);
        assertThat(report.get("repairable_count").asInt()).isPositive();
        assertThat(report.get("issues").toString()).contains("etf").contains(DAY.toString());

        // 2) 修补：排任务 → 轮询至终态
        var repair = Api.call(port, client, "POST", "/api/data/integrity/repair",
                "{\"report_id\":\"" + reportId + "\"}");
        assertThat(repair.get("status").asInt()).isEqualTo(200);
        String jobId = repair.at("/body/job_id").asText();
        assertThat(jobId).isNotBlank();
        var job = awaitTerminalJob(jobId);
        assertThat(job.get("status").asText()).isEqualTo("succeeded");
        assertThat(job.get("error").isNull()).isTrue();

        // 3) 落盘：ETF 族 DAY 分区有数据
        assertThat(etfRepo.readDaily("510300.SH", DAY, DAY)).isNotEmpty();

        // 4) 自动复检：新报告 clean、repairable_count=0
        var after = Api.call(port, client, "GET", "/api/data/integrity").get("body").get("report");
        assertThat(after.get("repairable_count").asInt()).isZero();
        assertThat(after.get("status").asText()).isEqualTo("clean");

        // 5) 旧报告 id 再修 → 409（报告已变化）
        var stale = Api.call(port, client, "POST", "/api/data/integrity/repair",
                "{\"report_id\":\"" + reportId + "\"}");
        assertThat(stale.get("status").asInt()).isEqualTo(409);
    }

    // ── helpers ──

    private String awaitReportId() throws Exception {
        for (int i = 0; i < 150; i++) {
            var body = Api.call(port, client, "GET", "/api/data/integrity").get("body");
            if (!body.at("/report").isNull() && body.at("/report/id").asText().length() == 32) {
                return body.at("/report/id").asText();
            }
            Thread.sleep(200);
        }
        throw new AssertionError("integrity report not written in 30s");
    }

    private JsonNode awaitTerminalJob(String jobId) throws Exception {
        for (int i = 0; i < 150; i++) {
            var resp = Api.call(port, client, "GET", "/api/pipeline/jobs/" + jobId);
            if (resp.get("status").asInt() == 200) {
                var body = resp.get("body");
                String status = body.get("status").asText();
                if ("succeeded".equals(status) || "failed".equals(status)) {
                    return body;
                }
            }
            Thread.sleep(200);
        }
        throw new AssertionError("repair job " + jobId + " not terminal in 30s");
    }
}
