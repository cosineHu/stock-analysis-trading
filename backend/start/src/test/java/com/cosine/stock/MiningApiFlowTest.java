package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.io.LocalOutputFile;
import org.junit.jupiter.api.Assumptions;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M4.5 票04：mining 端点 HTTP 全流程（Testcontainers + 真 worker；python 守卫
 * assumeTrue）。链路：创建（POST /runs）→ SSE（progress + 终态 + Last-Event-ID）
 * → 详情投影 → result 门（200 投影/409 非终态/422 失败终态）→ cancel 协作链 →
 * 签名去重 400 → 跨用户隔离 404 → 配额 429 → 校验 fail-closed 400。
 *
 * <p>时间预算：exploratory 单因子冒烟（CI 暖机后秒级；冷启动首跑为 SSE/终态
 * 等待主耗时）——@Timeout(900) 兜底防挂死。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MiningApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final String PYTHON = System.getProperty("mining.python",
            System.getenv().getOrDefault("MINING_PYTHON", "python"));

    static final int TRADING_DAYS = 225;
    /** 夹具首末日（seedEnriched 同锚）：显式传给 /auto——缺省 end=today 的滚动
     * 365 天筛选窗会随日历漂移刮出夹具尾部（225 日夹具结束于 2025-11-14，
     * today−365 逐日逼近并越过它，尾部样本逐日缩水直至 t 统计门槛翻转——
     * 2026-11-11 CI 双次红的根因）。显式窗口让筛选面恒为全夹具，确定性。 */
    static final java.time.LocalDate FIXTURE_FIRST = java.time.LocalDate.of(2025, 1, 6);
    static final java.time.LocalDate FIXTURE_LAST =
            tradingDays(FIXTURE_FIRST, TRADING_DAYS).get(TRADING_DAYS - 1);
    /**
     * 8 标的：L1 初筛需要可检出的截面动量结构——2 标的正弦夹具在 b8303417f
     * 新筛选链下 0 达标（样本不足/预测力弱），8 标的强斜率梯度让 momentum
     * 族 IC/IR 显著（斜率随 si 递增 → 截面排序稳定）。
     */
    static final List<String> SYMBOLS = List.of(
            "600001.SH", "000002.SZ", "600003.SH", "000004.SZ",
            "600005.SH", "000006.SZ", "600007.SH", "000008.SZ");

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("mining-api-flow");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String generation;

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        // app.mining.worker-script 留空——端点链走仓库真实 mining_worker.py（生产同源）
    }

    @LocalServerPort
    int port;

    @BeforeAll
    static void seed() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(),
                "python 不可用（mining 端点流测试跳过，CI 无 python 不红）");
        generation = UUID.randomUUID().toString().replace("-", "");
        seedEnriched();
        seedInstruments();
        seedStrategy();
        writeMarker();
        for (String sub : List.of("user_data/strategies", "strategies/custom",
                "strategies/ai", "strategies/composite")) {
            Files.createDirectories(dataDir.resolve(sub));
        }
    }

    /**
     * 上游「策略去内置化」后 worker 策略面只扫 data_dir/strategies/{custom,ai,
     * composite}（seeds/ 仅为老用户升级迁移面，worker 不读）——夹具按上游新契约
     * 把请求引用的 ma_golden_cross 种子补入 strategies/custom。
     */
    static void seedStrategy() throws Exception {
        com.cosine.stock.testsupport.MiningStrategySeed.seedGoldenCross(dataDir);
    }

    // ─────────────────────────────────────────────── AC: 全流程

    @Test
    @Order(1)
    @Timeout(900)
    void createRunThenSseEventsThenDetailThenResultProjection() throws Exception {
        HttpClient client = Api.loginClient(port, "admin");
        String base = base();

        // ── 创建（fail-closed 校验通过；真 worker 生产同源）
        HttpResponse<String> created = client.send(post(base + "/api/backtest/mining/runs",
                miningRequestJson()), HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).as("创建 200").isEqualTo(200);
        JsonNode createdBody = JSON.readTree(created.body());
        String runId = createdBody.get("run_id").asText();
        assertThat(runId).as("服务端 run_id 32 hex").hasSize(32).doesNotContain("-");
        assertThat(createdBody.get("status").asText()).isIn("queued", "running");
        assertThat(createdBody.get("reused").asBoolean()).isFalse();
        assertThat(createdBody.get("signature").asText()).hasSize(64);

        // ── 签名去重（run active 时）：同参同用户再提交 → 400 MINING-DUP
        //（终态不占用签名面——断言必须落在终态等待之前）
        HttpResponse<String> dupActive = client.send(post(base + "/api/backtest/mining/runs",
                miningRequestJson()), HttpResponse.BodyHandlers.ofString());
        assertThat(dupActive.statusCode()).as("活跃同参去重 400").isEqualTo(400);
        assertThat(JSON.readTree(dupActive.body()).get("errCode").asText())
                .isEqualTo("MINING-DUP");

        // ── SSE：progress 事件 + 终态事件（Last-Event-ID 0 从头回放）
        var sse = Api.readSseUntilTerminal(client, base + "/api/backtest/mining/runs/"
                + runId + "/events", null, MINING_TERMINAL_EVENTS);
        assertThat(sse.eventNames()).as("SSE 含 running/progress 事件")
                .contains("running");
        assertThat(sse.eventNames()).as("SSE 终态收流")
                .containsAnyOf("succeeded", "succeeded_with_budget_exhausted");
        String terminal = sse.eventNames().get(sse.eventNames().size() - 1);
        JsonNode terminalPayload = JSON.readTree(sse.payloads().get(sse.payloads().size() - 1));
        assertThat(terminalPayload.get("status").asText()).isEqualTo(terminal);
        // 游标续传：Last-Event-ID=末次 id → 只回终态之后（空流或终态补发）
        long lastId = Long.parseLong(sse.lastEventId());

        // ── 详情投影（_project_run 形状逐键）
        HttpResponse<String> detail = client.send(get(base
                + "/api/backtest/mining/runs/" + runId), HttpResponse.BodyHandlers.ofString());
        assertThat(detail.statusCode()).as("详情 200").isEqualTo(200);
        JsonNode run = JSON.readTree(detail.body());
        assertThat(run.get("status").asText()).isEqualTo(terminal);
        assertThat(run.hasNonNull("signature")).isTrue();
        assertThat(run.get("request").get("factor_names").get(0).asText())
                .isEqualTo("momentum_20d");
        assertThat(run.get("source").asText()).isEqualTo("manual");
        assertThat(run.has("created_at")).isTrue();
        assertThat(run.get("summary")).as("成功族 summary compact 非空").isNotNull();
        assertThat(run.get("summary").get("candidate_count").asInt()).isGreaterThanOrEqualTo(0);

        // ── Last-Event-ID 续传：终态游标后无新事件（服务端立即收流）
        var replay = Api.readSseUntilTerminal(client, base
                + "/api/backtest/mining/runs/" + runId + "/events", lastId, MINING_TERMINAL_EVENTS);
        assertThat(replay.eventNames()).as("终态游标后仅终态补发（幂等收流）")
                .containsAnyOf("succeeded", "succeeded_with_budget_exhausted");

        // ── result 投影（成功终态 → 200；候选带达标门）
        HttpResponse<String> result = client.send(get(base
                + "/api/backtest/mining/runs/" + runId + "/result"),
                HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).as("result 200").isEqualTo(200);
        JsonNode resultBody = JSON.readTree(result.body());
        assertThat(resultBody.get("run_id").asText()).isEqualTo(runId);
        assertThat(resultBody.has("candidates")).isTrue();
        assertThat(resultBody.has("factors")).isTrue();
        assertThat(resultBody.has("correlation")).isTrue();
        assertThat(resultBody.get("correlation").has("labels")).isTrue();
        assertThat(resultBody.has("regimes")).isTrue();
        assertThat(resultBody.has("telemetry")).isTrue();
        assertThat(resultBody.get("summary").has("peak_rss_bytes")).isTrue();
        resultBody.get("candidates").forEach(candidate -> {
            assertThat(candidate.has("gate")).isTrue();
            assertThat(candidate.get("gate").has("qualified")).isTrue();
            assertThat(candidate.get("gate").has("reasons")).isTrue();
        });
    }

    @Test
    @Order(2)
    @Timeout(300)
    void cancelChainProducesTerminalCancelledAndResultGate422() throws Exception {
        HttpClient client = Api.loginClient(port, "admin");
        String base = base();

        String runId = createRun(client, base);
        try {
            // 非终态 → result 409（终态失败族之外的门槛）
            HttpResponse<String> pending = client.send(get(base
                    + "/api/backtest/mining/runs/" + runId + "/result"),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(pending.statusCode()).as("非终态 result 409").isEqualTo(409);

            // 协作取消链：cancel → cancelling/cancelled 投影 → 终态 cancelled
            HttpResponse<String> cancelled = client.send(post(base
                    + "/api/backtest/mining/runs/" + runId + "/cancel", "{}"),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(cancelled.statusCode()).as("取消 200").isEqualTo(200);
            assertThat(JSON.readTree(cancelled.body()).get("status").asText())
                    .isEqualTo("cancelling");

            awaitTerminal(client, base, runId, "cancelled", 120);

            // 已终态再取消 → 400 RUN_STATE_INVALID
            HttpResponse<String> again = client.send(post(base
                    + "/api/backtest/mining/runs/" + runId + "/cancel", "{}"),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(again.statusCode()).as("终态再取消 400").isEqualTo(400);

            // 失败终态族 → result 422
            HttpResponse<String> result = client.send(get(base
                    + "/api/backtest/mining/runs/" + runId + "/result"),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(result.statusCode()).as("cancelled 终态 result 422").isEqualTo(422);
        } finally {
            // 失败兜底：不留活跃 run 毒化 Order3 的同参创建（CI run#62 教训）
            client.send(post(base + "/api/backtest/mining/runs/" + runId + "/cancel", "{}"),
                    HttpResponse.BodyHandlers.ofString());
            awaitTerminal(client, base, runId, "cancelled", 60);
        }
    }

    @Test
    @Order(3)
    @Timeout(300)
    void crossUserIsolationAndQuota429AndValidationFailClosed() throws Exception {
        HttpClient admin = Api.loginClient(port, "admin");
        HttpClient other = Api.loginClient(port, "miner");
        String base = base();

        String runId = createRun(admin, base, singleSymbolRequestJson());

        // 跨用户：详情/取消/SSE/result 全 404（不泄露存在性）
        assertThat(other.send(get(base + "/api/backtest/mining/runs/" + runId),
                HttpResponse.BodyHandlers.ofString()).statusCode()).as("跨用户详情 404")
                .isEqualTo(404);
        assertThat(other.send(post(base + "/api/backtest/mining/runs/" + runId + "/cancel",
                "{}"), HttpResponse.BodyHandlers.ofString()).statusCode())
                .as("跨用户取消 404").isEqualTo(404);
        assertThat(other.send(get(base + "/api/backtest/mining/runs/" + runId + "/result"),
                HttpResponse.BodyHandlers.ofString()).statusCode()).as("跨用户 result 404")
                .isEqualTo(404);
        assertThat(other.send(get(base + "/api/backtest/mining/runs/" + runId + "/events"),
                HttpResponse.BodyHandlers.ofString()).statusCode()).as("跨用户 SSE 404")
                .isEqualTo(404);

        // 列表：本人域（admin 看得到自己；other 空列表）
        JsonNode adminList = JSON.readTree(admin.send(
                get(base + "/api/backtest/mining/runs?limit=50"),
                HttpResponse.BodyHandlers.ofString()).body());
        assertThat(adminList.get("items").size()).isGreaterThanOrEqualTo(1);
        JsonNode otherList = JSON.readTree(other.send(
                get(base + "/api/backtest/mining/runs?limit=50"),
                HttpResponse.BodyHandlers.ofString()).body());
        assertThat(otherList.get("items")).as("other 无 mining run").isEmpty();

        // 配额 429：running run 占住单用户并发 1 → force 绕过签名去重落到并发闸
        //（MINING-QUOTA；不依赖 userId 猜测——submitPath 编排测试已证两闸次序）
        HttpResponse<String> quotaHit = admin.send(post(base + "/api/backtest/mining/runs",
                singleSymbolRequestJson().replace("}", ",\"force\":true}")),
                HttpResponse.BodyHandlers.ofString());
        assertThat(quotaHit.statusCode()).as("并发上限触达 429").isEqualTo(429);
        assertThat(JSON.readTree(quotaHit.body()).get("errCode").asText())
                .isEqualTo("MINING-QUOTA");

        // 校验 fail-closed：未知因子 / 非法档位 → 400
        HttpResponse<String> unknownFactor = admin.send(post(base + "/api/backtest/mining/runs",
                "{\"factor_names\":[\"no_such_factor\"],\"strategy_ids\":[\"ma_golden_cross\"]}"),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unknownFactor.statusCode()).as("未知因子 400").isEqualTo(400);
        HttpResponse<String> badProfile = admin.send(post(base + "/api/backtest/mining/runs",
                "{\"factor_names\":[\"momentum_20d\"],\"strategy_ids\":[\"ma_golden_cross\"],"
                        + "\"budget_profile\":\"turbo\"}"),
                HttpResponse.BodyHandlers.ofString());
        assertThat(badProfile.statusCode()).as("未知预算档位 400").isEqualTo(400);

        // 收尾：取消 active run（释放全局槽，不毒化后续）
        admin.send(post(base + "/api/backtest/mining/runs/" + runId + "/cancel", "{}"),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @Order(4)
    @Timeout(300)
    void availabilityPreflightRejectsIneligibleProfileBeforeRunCreation() throws Exception {
        HttpClient client = Api.loginClient(port, "admin");
        String base = base();

        // 夹具 225 bars：balanced 需 786（3 外折）→ 请求级 400（TSP require_
        // mining_availability 同语义），而非 200 创建注定失败的 run
        HttpResponse<String> autoResp = client.send(post(base + "/api/backtest/mining/auto",
                "{\"budget_profile\":\"balanced\"}"), HttpResponse.BodyHandlers.ofString());
        assertThat(autoResp.statusCode()).as("auto 档位 bar 不足 400").isEqualTo(400);
        JsonNode autoBody = JSON.readTree(autoResp.body());
        assertThat(autoBody.get("errCode").asText()).isEqualTo("MINING-DATA");
        assertThat(autoBody.get("errMessage").asText())
                .as("上游 require_mining_availability 同款措辞")
                .contains("balanced mining requires at least 786 enriched trading bars")
                .contains("3 outer folds");

        // 手动 /runs 同一 fail-closed（上游 start_run line211 同款前置校验）
        HttpResponse<String> manualResp = client.send(post(base + "/api/backtest/mining/runs",
                "{\"factor_names\":[\"momentum_20d\"],\"strategy_ids\":[\"ma_golden_cross\"],"
                        + "\"budget_profile\":\"balanced\"}"),
                HttpResponse.BodyHandlers.ofString());
        assertThat(manualResp.statusCode()).as("手动 balanced 400").isEqualTo(400);
        assertThat(JSON.readTree(manualResp.body()).get("errCode").asText())
                .isEqualTo("MINING-DATA");

        // 400 均为提交前拒绝（run 创建只在 200 路径）→ 列表无新增必败 run
        JsonNode runs = JSON.readTree(client.send(get(base + "/api/backtest/mining/runs?limit=50"),
                HttpResponse.BodyHandlers.ofString()).body());
        runs.get("items").forEach(item -> assertThat(item.get("source").asText())
                .as("无 auto 来源 run 落库").isNotEqualTo("auto"));
    }

    @Test
    @Order(5)
    @Timeout(300)
    void autoScreeningPassesSelectedBudgetProfileIntoRun() throws Exception {
        HttpClient client = Api.loginClient(port, "admin");
        String base = base();

        // exploratory 筛选达标 → 创建 run 的 request 必须透传所选档位
        //（回归：auto 组装曾静默丢 budget_profile——run 恒按缺省 balanced 执行）
        HttpResponse<String> resp = client.send(post(base + "/api/backtest/mining/auto",
                ("{\"budget_profile\":\"exploratory\",\"start\":\"%s\",\"end\":\"%s\"}")
                        .formatted(FIXTURE_FIRST, FIXTURE_LAST)),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).as("exploratory 筛选+创建 200").isEqualTo(200);
        JsonNode body = JSON.readTree(resp.body());
        assertThat(body.get("started").asBoolean())
                .as("夹具应筛出达标因子（否则 profile 透传回归未触达）").isTrue();
        assertThat(body.get("run").get("request").get("budget_profile").asText())
                .as("auto 透传所选档位进 run").isEqualTo("exploratory");

        // 收尾：取消真跑 run，不占全局槽
        String runId = body.get("run").get("run_id").asText();
        client.send(post(base + "/api/backtest/mining/runs/" + runId + "/cancel", "{}"),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @Order(6)
    void startupSeederPopulatedCustomStrategiesFromVendoredSeeds() throws Exception {
        // 启动补种（MiningStrategySeeder @EventListener(ApplicationReadyEvent)）：
        // 本上下文 dataDir 的 custom/ 必须补入 vendored seeds 全集 + 幂等标记。
        // fixture 手工补种只写 ma_golden_cross 一个文件——全集在场只能来自启动面
        //（同时闭合「Java 提交面放行 builtin id、worker 端 unknown strategy」缺口）。
        Path custom = dataDir.resolve("strategies").resolve("custom");
        Path marker = custom.resolve(".seeded_v1");
        assertThat(marker).as("幂等标记（ApplicationReadyEvent 已跑）").isRegularFile();
        assertThat(Files.readString(marker, StandardCharsets.UTF_8))
                .as("标记内容与上游同款格式").startsWith("seeded: ");
        List<String> vendored = com.cosine.stock.testsupport.MiningStrategySeed.vendoredSeedNames();
        assertThat(vendored).as("vendored 种子面非空").isNotEmpty();
        for (String name : vendored) {
            assertThat(custom.resolve(name)).as("启动补种 " + name).isRegularFile();
        }
    }

    // ─────────────────────────────────────────────── HTTP 小工具

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    /** SSE 终态事件集（worker 状态机终族；Api.readSseUntilTerminal 断流谓词）。 */
    private static final Set<String> MINING_TERMINAL_EVENTS =
            Set.of("succeeded", "succeeded_with_budget_exhausted", "failed",
                    "cancelled", "interrupted", "skipped_prerequisite");

    private static HttpRequest get(String url) {
        return HttpRequest.newBuilder(URI.create(url)).GET().build();
    }

    private static HttpRequest post(String url, String body) {
        return HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
    }

    private static String miningRequestJson() {
        return "{\"factor_names\":[\"momentum_20d\"],\"strategy_ids\":[\"ma_golden_cross\"],"
                + "\"symbols\":[\"600001.SH\",\"000002.SZ\"],\"asset_type\":\"stock\","
                + "\"budget_profile\":\"exploratory\",\"forward_horizon\":5,"
                + "\"max_combination_factors\":1,\"beam_width\":2,\"max_finalists\":2}";
    }

    /** Order3 专用变体（单标的——signature 与 Order1/2 不同域，防活跃 run 撞 DUP）。 */
    private static String singleSymbolRequestJson() {
        return "{\"factor_names\":[\"momentum_20d\"],\"strategy_ids\":[\"ma_golden_cross\"],"
                + "\"symbols\":[\"600001.SH\"],\"asset_type\":\"stock\","
                + "\"budget_profile\":\"exploratory\",\"forward_horizon\":5,"
                + "\"max_combination_factors\":1,\"beam_width\":2,\"max_finalists\":2}";
    }

    private String createRun(HttpClient client, String base) throws Exception {
        return createRun(client, base, miningRequestJson());
    }

    private String createRun(HttpClient client, String base, String body) throws Exception {
        HttpResponse<String> created = client.send(post(base + "/api/backtest/mining/runs",
                body), HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).as("创建 200").isEqualTo(200);
        return JSON.readTree(created.body()).get("run_id").asText();
    }

    /** 轮询至终态（详情投影 status 面）。 */
    private static void awaitTerminal(HttpClient client, String base, String runId,
                                      String expected, long seconds) throws Exception {
        long deadline = System.currentTimeMillis() + seconds * 1000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> detail = client.send(get(base
                    + "/api/backtest/mining/runs/" + runId), HttpResponse.BodyHandlers.ofString());
            if (detail.statusCode() == 200
                    && expected.equals(JSON.readTree(detail.body()).get("status").asText())) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("run " + runId + " 未在 " + seconds + "s 内进入 " + expected);
    }

    // ─────────────────────────────────────────────── python 守卫 + 合成 DATA_DIR

    static boolean pythonAvailable() {
        try {
            Process p = new ProcessBuilder(PYTHON, "-c",
                    "import numpy, polars, duckdb, psutil, pydantic, pydantic_settings")
                    .redirectErrorStream(true).start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    static List<LocalDate> tradingDays(LocalDate from, int count) {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = from;
        while (days.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    static double closeAt(int dayIndex, int symbolIndex) {
        double wave = 1.0 + 0.18 * Math.sin(dayIndex / 5.0 + symbolIndex * 1.7)
                + 0.08 * Math.sin(dayIndex / 2.1 + symbolIndex);
        // 斜率随 symbolIndex 递增：截面动量排序跨日稳定（IC 显著）
        return (10.0 + symbolIndex * 3.0 + dayIndex * (0.02 + symbolIndex * 0.06)) * wave;
    }

    static void seedEnriched() {
        ParquetEnrichedRepository repository = new ParquetEnrichedRepository(dataDir.toString());
        List<LocalDate> days = tradingDays(LocalDate.of(2025, 1, 6), TRADING_DAYS);
        List<EnrichedRow> batch = new ArrayList<>();
        for (int i = 0; i < days.size(); i++) {
            for (int si = 0; si < SYMBOLS.size(); si++) {
                String symbol = SYMBOLS.get(si);
                double close = closeAt(i, si);
                double volume = (1_000_000.0 + i * 1000.0) * (i % 5 == si ? 1.4 : 0.7);
                KlineRow raw = new KlineRow(symbol, days.get(i),
                        close * 0.995, close * 1.01, close * 0.99, close, volume, 5e8 + i * 1e5);
                batch.add(EnrichedRow.builder(raw, raw)
                        .streaks(new LimitStreak(0, 0))
                        .turnoverRate(1.5)
                        .build());
            }
            if (batch.size() >= 50) {
                repository.upsert(batch);
                batch.clear();
            }
        }
        repository.upsert(batch);
    }

    static void seedInstruments() throws Exception {
        Schema schema = new Schema.Parser().parse("""
                {"type":"record","name":"instruments","fields":[
                  {"name":"symbol","type":"string"},
                  {"name":"name","type":"string"},
                  {"name":"float_shares","type":"double"},
                  {"name":"total_shares","type":"double"}
                ]}""");
        Path file = dataDir.resolve("instruments").resolve("instruments.parquet");
        Files.createDirectories(file.getParent());
        try (var writer = AvroParquetWriter.<GenericRecord>builder(new LocalOutputFile(file))
                .withSchema(schema).build()) {
            for (int si = 0; si < SYMBOLS.size(); si++) {
                GenericRecord rec = new GenericData.Record(schema);
                rec.put("symbol", SYMBOLS.get(si));
                rec.put("name", "种子标的" + si);
                rec.put("float_shares", 1e9 * (si + 1));
                rec.put("total_shares", 1.2e9 * (si + 1));
                writer.write(rec);
            }
        }
    }

    static void writeMarker() throws Exception {
        Map<String, Object> marker = Map.of(
                "state", "ready",
                "generation", generation,
                "updated_at_ns", System.nanoTime());
        Files.writeString(dataDir.resolve(".matrix_generation_stock.json"),
                JSON.writeValueAsString(marker), StandardCharsets.UTF_8);
    }
}
