package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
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

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    static final List<String> SYMBOLS = List.of("600001.SH", "000002.SZ");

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
        writeMarker();
        for (String sub : List.of("user_data/strategies", "strategies/custom",
                "strategies/ai", "strategies/composite")) {
            Files.createDirectories(dataDir.resolve(sub));
        }
    }

    // ─────────────────────────────────────────────── AC: 全流程

    @Test
    @Order(1)
    @Timeout(900)
    void createRunThenSseEventsThenDetailThenResultProjection() throws Exception {
        HttpClient client = newClient();
        String base = base();
        loginAdmin(client, base);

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
        SseRun sse = readSseUntilTerminal(client, base + "/api/backtest/mining/runs/"
                + runId + "/events", null);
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
        SseRun replay = readSseUntilTerminal(client, base
                + "/api/backtest/mining/runs/" + runId + "/events", lastId);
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
        HttpClient client = newClient();
        String base = base();
        loginAdmin(client, base);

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
        HttpClient admin = newClient();
        HttpClient other = newClient();
        String base = base();
        loginAdmin(admin, base);
        loginOther(other, base);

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

    // ─────────────────────────────────────────────── HTTP 小工具

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private static HttpClient newClient() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** 首个注册用户自动 ADMIN（auth 面惯例）；已存在则 400 忽略。 */
    private static void loginAdmin(HttpClient client, String base) throws Exception {
        login(client, base, "admin", "secret123");
    }

    private static void loginOther(HttpClient client, String base) throws Exception {
        client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/register"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\":\"miner\",\"password\":\"secret123\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        login(client, base, "miner", "secret123");
    }

    private static void login(HttpClient client, String base, String username, String password)
            throws Exception {
        client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/register"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> resp = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).as("登录 " + username).isEqualTo(200);
    }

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

    /** SSE 读取：event:/data: 行解析到终态事件即断流返回（含 Last-Event-ID 游标）。 */
    private record SseRun(List<String> eventNames, List<String> payloads, String lastEventId) {
    }

    private SseRun readSseUntilTerminal(HttpClient client, String url, Long lastEventId)
            throws Exception {
        List<String> names = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        String lastId = null;
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "text/event-stream").GET();
        if (lastEventId != null) {
            builder.header("Last-Event-ID", String.valueOf(lastEventId));
        }
        HttpResponse<InputStream> resp = client.send(builder.build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(resp.statusCode()).as("SSE 200").isEqualTo(200);
        try (InputStream in = resp.body();
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            String eventName = null;
            long deadline = System.currentTimeMillis() + 600_000;
            while ((line = reader.readLine()) != null) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError("SSE 600s 未收流: " + names);
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    payloads.add(line.substring("data:".length()).trim());
                } else if (line.startsWith("id:")) {
                    lastId = line.substring("id:".length()).trim();
                } else if (line.isEmpty() && eventName != null) {
                    names.add(eventName);
                    if (isTerminal(eventName)) {
                        break;
                    }
                    eventName = null;
                }
            }
        }
        return new SseRun(names, payloads, lastId == null ? "0" : lastId);
    }

    private static boolean isTerminal(String eventName) {
        return List.of("succeeded", "succeeded_with_budget_exhausted", "failed",
                "cancelled", "interrupted", "skipped_prerequisite").contains(eventName);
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
        return (10.0 + symbolIndex * 3.0 + dayIndex * 0.01) * wave;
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
