package com.cosine.stock;

import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.testsupport.Api;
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

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 策略守护 API 全链路（票05/06/07/08 验收；.scratch/guardian/spec.md）。
 *
 * <p>守最易回归的契约面：
 * <ol>
 *   <li><b>投影键</b>——overview items 逐键（name/status/baseline{...}/
 *       checks_count/consecutive_watch/alert/last_check）是前端真读面；</li>
 *   <li><b>单飞 409</b>——前端按钮禁用依赖 active_run 非空；</li>
 *   <li><b>联动重置</b>——watch≥retire 双双回 0.2/0.5（上游 preferences 历史
 *       行为，非校验拒绝）；</li>
 *   <li><b>空数据诚实路径</b>——无 enriched → adopt 400 指明数据面缺失；
 *       有分区无 parquet → 复验 skipped（不造数）；lab report 恒 200 空统计。</li>
 * </ol>
 *
 * <p>用例有共享数据面（enriched 分区目录/档案目录），@Order 串行固化状态序；
 * 单飞语义要求同一时刻至多一个 ACTIVE run——每个提交用例结束前等终态。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(900)
@Testcontainers
class GuardianFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("guardian-s1");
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

    @Autowired
    ParquetEnrichedRepository enrichedRepository;

    HttpClient client;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "aguard");
    }

    @Test
    @Order(1)
    void adoptWithoutEnrichedDataIsNamedReject() throws Exception {
        // 尚未播种任何 enriched 分区 → adopt 400 指明数据面缺失（诚实拒绝）
        var res = Api.call(port, client, "POST",
                "/api/backtest/guardian/ma_golden_cross/adopt", "{}");
        assertThat(res.get("status").asInt()).isEqualTo(400);
        assertThat(res.at("/body/errMessage").asText()).contains("enriched");
    }

    @Test
    @Order(2)
    void adoptValidatesStrategyAndObjective() throws Exception {
        // 未知策略 → 404（上游 :152-154 同语义，先于数据面校验）
        var unknown = Api.call(port, client, "POST",
                "/api/backtest/guardian/no_such_strategy/adopt", "{}");
        assertThat(unknown.get("status").asInt()).isEqualTo(404);
        // objective 白名单外 → 400（GUARDIAN-OBJ；win_rate 属上游 DEGENERATE 面）
        var badObjective = Api.call(port, client, "POST",
                "/api/backtest/guardian/ma_golden_cross/adopt",
                "{\"objective\":\"win_rate\"}");
        assertThat(badObjective.get("status").asInt()).isEqualTo(400);
        assertThat(badObjective.at("/body/errCode").asText()).isEqualTo("GUARDIAN-OBJ");
    }

    @Test
    @Order(3)
    void configGetHasFiveSnakeKeys() throws Exception {
        var res = Api.call(port, client, "GET", "/api/backtest/guardian/config");
        assertThat(res.get("status").asInt()).isEqualTo(200);
        var body = res.get("body");
        assertThat(body.get("guardian_schedule_enabled").asBoolean()).isFalse();
        assertThat(body.get("guardian_watch_pct").asDouble()).isEqualTo(0.2);
        assertThat(body.get("guardian_retire_pct").asDouble()).isEqualTo(0.5);
        assertThat(body.get("guardian_k_max").asInt()).isEqualTo(4);
        assertThat(body.get("guardian_lab_mined_slot_limit").asInt()).isEqualTo(10);
    }

    @Test
    @Order(4)
    void configPatchValidatesMergesAndLinkResets() throws Exception {
        var ok = Api.call(port, client, "PATCH", "/api/backtest/guardian/config",
                "{\"guardian_k_max\":3,\"guardian_lab_mined_slot_limit\":20}");
        assertThat(ok.get("status").asInt()).isEqualTo(200);
        assertThat(ok.at("/body/guardian_k_max").asInt()).isEqualTo(3);
        assertThat(ok.at("/body/guardian_lab_mined_slot_limit").asInt()).isEqualTo(20);
        // watch ≥ retire → 联动重置 0.2/0.5（不是拒绝）
        var reset = Api.call(port, client, "PATCH", "/api/backtest/guardian/config",
                "{\"guardian_watch_pct\":0.9}");
        assertThat(reset.get("status").asInt()).isEqualTo(200);
        assertThat(reset.at("/body/guardian_watch_pct").asDouble()).isEqualTo(0.2);
        assertThat(reset.at("/body/guardian_retire_pct").asDouble()).isEqualTo(0.5);
        // 空体 / 未知键 / 越界 → 400
        assertThat(Api.call(port, client, "PATCH", "/api/backtest/guardian/config", "{}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "PATCH", "/api/backtest/guardian/config",
                "{\"no_such\":1}").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "PATCH", "/api/backtest/guardian/config",
                "{\"guardian_k_max\":9}").get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(5)
    void adoptThenRecheckSkipsThenDrop() throws Exception {
        seedEnrichedDirs(40);
        var adopt = Api.call(port, client, "POST",
                "/api/backtest/guardian/ma_golden_cross/adopt", "{}");
        assertThat(adopt.get("status").asInt()).isEqualTo(200);
        assertThat(adopt.at("/body/ok").asBoolean()).isTrue();
        String runId = adopt.at("/body/run_id").asText();
        assertThat(runId).isNotBlank();

        // trailing 基线无 score → 首跑标定；分区仅 40 日 < 252 → 标定不可用 →
        // 诚实 error check（run 仍 succeeded、单策略失败不中断，上游同语义）
        var run = awaitRun(runId);
        assertThat(run.path("status").asText()).isEqualTo("succeeded");
        assertThat(run.path("summary").path("errors").asInt()).as("summary=%s", run).isEqualTo(1);
        var overview0 = Api.call(port, client, "GET", "/api/backtest/guardian/overview");
        var item0 = overview0.at("/body/items/0");
        assertThat(item0.path("status").asText()).isEqualTo("pending");
        assertThat(item0.path("checks_count").asInt()).isEqualTo(1);
        assertThat(item0.path("last_check").path("error").asText()).contains("标定");
        assertThat(Api.call(port, client, "POST",
                "/api/backtest/guardian/ma_golden_cross/drop").get("status").asInt()).isEqualTo(200);

        // skipped 路径：mining_gate 基线（score 在位、data_as_of=最新分区）→
        // 新交易日 0 → skipped（不造数、不触发回测）
        String latestDate = latestSeededDate();
        seedProfile("s_skip", "mining_gate", latestDate, "healthy");
        var rerun = Api.call(port, client, "POST",
                "/api/backtest/guardian/s_skip/rerun", "{}");
        assertThat(rerun.get("status").asInt()).isEqualTo(200);
        var skippedRun = awaitRun(rerun.at("/body/run_id").asText());
        assertThat(skippedRun.path("status").asText()).isEqualTo("succeeded");
        assertThat(skippedRun.path("summary").path("skipped").asInt()).as("summary=%s", skippedRun)
                .isEqualTo(1);
        assertThat(skippedRun.path("summary").path("checked").asInt()).isZero();

        // overview：skipped check 在位（skipped=true、reason 指明窗口不足）
        var overview = Api.call(port, client, "GET", "/api/backtest/guardian/overview");
        assertThat(overview.get("status").asInt()).isEqualTo(200);
        com.fasterxml.jackson.databind.JsonNode skipItem = null;
        for (var it : overview.at("/body/items")) {
            if ("s_skip".equals(it.path("strategy_id").asText())) {
                skipItem = it;
            }
        }
        assertThat(skipItem).as("s_skip 档案应在 overview").isNotNull();
        assertThat(skipItem.path("status").asText()).isEqualTo("healthy");
        assertThat(skipItem.path("baseline").path("kind").asText()).isEqualTo("mining_gate");
        assertThat(skipItem.path("checks_count").asInt()).isEqualTo(1);
        assertThat(skipItem.path("last_check").path("skipped").asBoolean()).isTrue();
        assertThat(skipItem.path("last_check").path("reason").asText()).contains("新交易日不足");
        assertThat(skipItem.path("consecutive_watch").asInt()).isZero();
        assertThat(skipItem.path("alert").asBoolean()).isFalse();

        // runs/{id}（内存面）投影键：request 为纯对象（非 JsonNode 自省垃圾）
        var detail = Api.call(port, client, "GET",
                "/api/backtest/guardian/runs/" + rerun.at("/body/run_id").asText());
        assertThat(detail.at("/body/run_id").asText())
                .isEqualTo(rerun.at("/body/run_id").asText());
        assertThat(detail.at("/body/request").isObject()).isTrue();
        assertThat(detail.at("/body/request/mode").asText()).isEqualTo("recheck");

        // drop → 200；再 drop → 404
        assertThat(Api.call(port, client, "POST",
                "/api/backtest/guardian/s_skip/drop").get("status").asInt()).isEqualTo(200);
        assertThat(Api.call(port, client, "POST",
                "/api/backtest/guardian/s_skip/drop").get("status").asInt()).isEqualTo(404);
    }

    @Test
    @Order(6)
    void runsRejectsOutOfBoundsLimit() throws Exception {
        assertThat(Api.call(port, client, "GET", "/api/backtest/guardian/runs?limit=0")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "GET", "/api/backtest/guardian/runs?limit=101")
                .get("status").asInt()).isEqualTo(400);
        var ok = Api.call(port, client, "GET", "/api/backtest/guardian/runs?limit=10");
        assertThat(ok.get("status").asInt()).isEqualTo(200);
        assertThat(ok.at("/body/items").isArray()).isTrue();
    }

    @Test
    @Order(7)
    void runDetailUnknownIs404() throws Exception {
        var res = Api.call(port, client, "GET", "/api/backtest/guardian/runs/deadbeef");
        assertThat(res.get("status").asInt()).isEqualTo(404);
        assertThat(res.at("/body/errCode").asText()).isEqualTo("GUARDIAN-NF");
    }

    @Test
    @Order(8)
    void combinationCreateCompositeLifecycle() throws Exception {
        // 组合落地全链（票08 真做）：combinations.json 直播建议对（扫描面机制已由
        // Order(9) 覆盖——此处聚焦 create 的 fail-closed 校验 + 幂等 + 入护 +
        // 组合可跑回测）。扫描的相关性判定依赖真实曲线波动，直写建议对保证确定性。
        seedEnrichedDirs(40);
        seedCombinationSuggestion("ma_golden_cross", "strong_open");
        var invalid = Api.call(port, client, "POST",
                "/api/backtest/guardian/combinations/create", "{\"a\":\"\"}");
        assertThat(invalid.get("status").asInt()).isEqualTo(400);
        // fail-closed：不在最新建议中的对 → 400（GUARDIAN-001，诚实拒绝非 501）
        var notSuggested = Api.call(port, client, "POST",
                "/api/backtest/guardian/combinations/create",
                "{\"a\":\"consecutive_limit_ups\",\"b\":\"strong_open\"}");
        assertThat(notSuggested.get("status").asInt()).isEqualTo(400);
        assertThat(notSuggested.at("/body/errMessage").asText()).contains("不在最新组合建议中");
        // 创建：幂等 id 派生 + 入护基线（provenance=guardian_combination）
        var create = Api.call(port, client, "POST",
                "/api/backtest/guardian/combinations/create",
                "{\"a\":\"ma_golden_cross\",\"b\":\"strong_open\"}");
        assertThat(create.get("status").asInt()).isEqualTo(200);
        assertThat(create.at("/body/ok").asBoolean()).isTrue();
        assertThat(create.at("/body/created").asBoolean()).isTrue();
        String comboId = create.at("/body/strategy_id").asText();
        assertThat(comboId).startsWith("guardian_combo_");
        // 幂等：同对重创建 → created:false
        var again = Api.call(port, client, "POST",
                "/api/backtest/guardian/combinations/create",
                "{\"a\":\"strong_open\",\"b\":\"ma_golden_cross\"}");
        assertThat(again.at("/body/created").asBoolean()).isFalse();
        assertThat(again.at("/body/strategy_id").asText()).isEqualTo(comboId);
        // overview 出现组合档案（自动入护：pending + trailing_reference 基线）
        var overview = Api.call(port, client, "GET", "/api/backtest/guardian/overview");
        com.fasterxml.jackson.databind.JsonNode comboItem = null;
        for (com.fasterxml.jackson.databind.JsonNode item : overview.at("/body/items")) {
            if (comboId.equals(item.path("strategy_id").asText())) {
                comboItem = item;
                break;
            }
        }
        assertThat(comboItem).as("组合档案应在 overview").isNotNull();
        // 投影契约键（provenance 面不进 overview 投影——存储层由 app 单测直验）
        assertThat(comboItem.path("status").asText()).isEqualTo("pending");
        assertThat(comboItem.path("baseline").path("kind").asText())
                .isEqualTo("trailing_reference");
        assertThat(comboItem.path("baseline").path("objective").asText()).isEqualTo("sharpe");
        // 组合可跑回测（composite 执行语义全链：children 展开评估 → 合并 → 引擎）
        seedStreakPanel(comboId);
        var runBody = "{\"strategy_id\":\"" + comboId + "\",\"symbols\":[\"600001.SH\"],"
                + "\"params\":{},\"start\":\"" + latestSeededDate().substring(0, 4) + "-01-01\","
                + "\"end\":\"" + latestSeededDate() + "\"}";
        var run = awaitStrategyRun(runBody);
        assertThat(run.at("/error").isNull()).isTrue();
        assertThat(run.at("/strategy_info/source").asText()).isEqualTo("composite");
        assertThat(run.at("/strategy_info/execution_backend").asText()).isEqualTo("composite");
        // 策略目录含组合（source=composite，前端可直跑）
        var strategies = Api.call(port, client, "GET", "/api/screener/strategies");
        com.fasterxml.jackson.databind.JsonNode comboEntry = null;
        for (com.fasterxml.jackson.databind.JsonNode preset : strategies.at("/body/presets")) {
            if (comboId.equals(preset.path("id").asText())) {
                comboEntry = preset;
                break;
            }
        }
        assertThat(comboEntry).as("策略目录应含组合").isNotNull();
        assertThat(comboEntry.path("source").asText()).isEqualTo("composite");
        assertThat(comboEntry.path("execution_backend").asText()).isEqualTo("composite");
    }

    /** combinations.json 直写单建议对（create 的 fail-closed 校验夹具）。 */
    private static void seedCombinationSuggestion(String a, String b) throws Exception {
        Path root = dataDir.resolve("user_data").resolve("strategy_guardian");
        Files.createDirectories(root);
        String doc = "{\"schema_version\":1,\"generated_at\":\"" + Instant.now() + "\","
                + "\"window_start\":\"2026-01-05\",\"window_end\":\"2026-03-01\","
                + "\"pairs_evaluated\":1,\"suggestions\":[{\"a\":\"" + a + "\",\"b\":\"" + b
                + "\",\"corr\":-0.5,\"common_days\":40}]}";
        Files.writeString(root.resolve("combinations.json"), doc, StandardCharsets.UTF_8);
    }

    /**
     * 连板序列面板（MinuteFillBacktestFlowTest 同款夹具）：600001.SH 平盘 30 日后
     * 1/2/3/4 连板——ma_golden_cross（ma5 上穿 ma20）、strong_open（+10% 高开大阳）、
     * consecutive_limit_ups（streak≥2）在末端窗口各自确定触发。
     */
    private void seedStreakPanel(String comboId) throws Exception {
        List<java.time.LocalDate> dates = new java.util.ArrayList<>();
        java.time.LocalDate day = java.time.LocalDate.of(2026, 1, 5);
        while (dates.size() < 34) {
            if (day.getDayOfWeek().getValue() <= 5) {
                dates.add(day);
            }
            day = day.plusDays(1);
        }
        java.time.LocalDate[] streakDates = dates.subList(30, 34)
                .toArray(new java.time.LocalDate[0]);
        double[] streakCloses = {11.0, 12.1, 13.31, 14.64};
        int[] streaks = {1, 2, 3, 4};
        List<com.cosine.stock.domain.indicator.EnrichedRow> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) {
            java.time.LocalDate date = dates.get(i);
            var raw = new com.cosine.stock.domain.market.KlineRow("600001.SH", date,
                    9.95, 10.1, 9.9, 10.0, 1_000_000.0, 8e8);
            rows.add(com.cosine.stock.domain.indicator.EnrichedRow.builder(raw, raw)
                    .streaks(new com.cosine.stock.domain.indicator.LimitStreak(0, 0))
                    .turnoverRate(5.0)
                    .build());
        }
        for (int i = 0; i < 4; i++) {
            java.time.LocalDate date = streakDates[i];
            double close = streakCloses[i];
            double prevClose = i == 0 ? 10.0 : streakCloses[i - 1];
            // 涨停形态：高开 3%+、收盘=最高（涨停锁板由矩阵锁标志按 close/raw_close 现算）
            var raw = new com.cosine.stock.domain.market.KlineRow("600001.SH", date,
                    prevClose * 1.05, close, prevClose * 1.02, close, 2_000_000.0, 1.6e9);
            rows.add(com.cosine.stock.domain.indicator.EnrichedRow.builder(raw, raw)
                    .streaks(new com.cosine.stock.domain.indicator.LimitStreak(streaks[i], 0))
                    .turnoverRate(8.0)
                    .build());
        }
        enrichedRepository.upsert(rows);
    }

    /** /strategy/run 异步发起 → 轮询至 done，回终态 result。 */
    private com.fasterxml.jackson.databind.JsonNode awaitStrategyRun(String body)
            throws Exception {
        for (int i = 0; i < 120; i++) {
            var resp = Api.call(port, client, "POST", "/api/backtest/strategy/run", body);
            if (resp.get("status").asInt() == 200
                    && !"running".equals(resp.at("/body/status").asText())) {
                assertThat(resp.at("/body/status").asText()).isEqualTo("done");
                return resp.at("/body/result");
            }
            Thread.sleep(500);
        }
        throw new AssertionError("strategy run did not finish in 60s");
    }

    @Test
    @Order(9)
    void combinationScanSucceedsWithHonestEmptySuggestions() throws Exception {
        seedEnrichedDirs(126);
        seedProfile("scan_a", "mining_gate", "2026-01-01", "healthy");
        seedProfile("scan_b", "mining_gate", "2026-01-01", "healthy");
        var scan = Api.call(port, client, "POST",
                "/api/backtest/guardian/combinations/scan", "{}");
        assertThat(scan.get("status").asInt()).isEqualTo(200);
        assertThat(scan.at("/body/ok").asBoolean()).isTrue();
        var run = awaitRun(scan.at("/body/run_id").asText());
        assertThat(run.path("status").asText()).isEqualTo("succeeded");
        assertThat(run.path("summary").path("mode").asText()).as("summary=%s", run).isEqualTo("combinations");
        assertThat(run.path("summary").path("healthy_count").asInt()).isEqualTo(2);
        // 无 parquet → 整窗回测失败 → 无可用曲线 → 0 对可评估、建议空（不造数）
        assertThat(run.path("summary").path("pairs_evaluated").asInt()).isZero();
        assertThat(run.path("summary").path("suggestions").asInt()).isZero();
        // combinations.json 无条件覆盖写（schema_version=1，防陈旧建议残留）
        var overview = Api.call(port, client, "GET", "/api/backtest/guardian/overview");
        var combinations = overview.at("/body/combinations");
        assertThat(combinations.path("schema_version").asInt()).isEqualTo(1);
        assertThat(combinations.path("pairs_evaluated").asInt()).isZero();
        assertThat(combinations.path("suggestions").isArray()).isTrue();
    }

    @Test
    @Order(10)
    void labReportAggregatesWithHonestEmptySections() throws Exception {
        var res = Api.call(port, client, "GET", "/api/backtest/lab/report");
        assertThat(res.get("status").asInt()).isEqualTo(200);
        assertThat(res.at("/body/generated_at").asText()).isNotBlank();
        assertThat(res.get("body").has("mining")).isTrue();
        // 本测试无挖掘 run → last_run null（不造数）
        assertThat(res.at("/body/mining/last_run").isNull()).isTrue();
        var guardian = res.at("/body/guardian");
        assertThat(guardian.get("profiles").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(guardian.get("by_status")).isNotNull();
        assertThat(guardian.get("alerts").asInt()).isGreaterThanOrEqualTo(0);
        var slots = res.at("/body/slots");
        // limit 与 config 端点同源（Order(4) 的 PATCH 可能已改值——对读而非硬编码）
        var config = Api.call(port, client, "GET", "/api/backtest/guardian/config");
        assertThat(slots.get("limit").asInt())
                .isEqualTo(config.at("/body/guardian_lab_mined_slot_limit").asInt());
        assertThat(slots.get("full").asBoolean()).isFalse();
        assertThat(res.get("body").has("combinations")).isTrue();
    }

    @Test
    @Order(11)
    void eventsStreamReachesTerminal() throws Exception {
        var adopt = Api.call(port, client, "POST",
                "/api/backtest/guardian/oversold_bounce/adopt", "{}");
        assertThat(adopt.get("status").asInt()).isEqualTo(200);
        String runId = adopt.at("/body/run_id").asText();
        var sse = Api.readSseUntilTerminal(client, "http://127.0.0.1:" + port
                + "/api/backtest/guardian/runs/" + runId + "/events", null,
                Set.of("succeeded", "failed", "cancelled", "interrupted"));
        // 游标回放从 queued 起；终态事件恰一个收流
        assertThat(sse.eventNames()).isNotEmpty();
        assertThat(sse.eventNames().getFirst()).isEqualTo("queued");
        assertThat(sse.eventNames().stream().filter(
                Set.of("succeeded", "failed", "cancelled", "interrupted")::contains)
                .count()).isEqualTo(1);
    }

    // ── 夹具 ──

    /** 空 parquet 分区目录（enriched 日历存在、数据面为空——诚实 skipped 路径）。 */
    private static void seedEnrichedDirs(int days) throws Exception {
        Path enriched = dataDir.resolve("kline_daily_enriched");
        Files.createDirectories(enriched);
        java.time.LocalDate d = java.time.LocalDate.of(2026, 1, 5);
        int added = 0;
        while (added < days) {
            if (d.getDayOfWeek().getValue() <= 5) {
                // createDirectories 幂等（重复播种追加新日期，不重建旧分区）
                Files.createDirectories(enriched.resolve("date=" + d));
                added++;
            }
            d = d.plusDays(1);
        }
    }

    /** 播种目录里的最新分区日（adopt 基线时点与 mining_gate data_as_of 夹具共用）。 */
    private static String latestSeededDate() throws Exception {
        Path enriched = dataDir.resolve("kline_daily_enriched");
        try (var stream = Files.list(enriched)) {
            return stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith("date="))
                    .map(n -> n.substring("date=".length()))
                    .max(String::compareTo)
                    .orElseThrow();
        }
    }

    /** 直写单档案（kind/data_as_of/status 可编程——skipped/healthy 夹具）。 */
    private static void seedProfile(String id, String kind, String dataAsOf,
                                    String status) throws Exception {
        Path root = dataDir.resolve("user_data").resolve("strategy_guardian");
        Files.createDirectories(root);
        String profile = ""
                + "{\"schema_version\":1,\"strategy_id\":\"" + id + "\","
                + "\"baseline\":{\"kind\":\"" + kind + "\",\"data_as_of\":\"" + dataAsOf + "\","
                + "\"objective\":\"sharpe\",\"metrics\":{\"score\":1.0,\"n_trades\":200},"
                + "\"provenance\":{},\"created_at\":\"" + Instant.now() + "\"},"
                + "\"status\":\"" + status + "\",\"status_reason\":null,"
                + "\"status_since\":\"" + Instant.now() + "\","
                + "\"checks\":[],\"created_at\":\"" + Instant.now() + "\","
                + "\"updated_at\":\"" + Instant.now() + "\"}";
        Files.writeString(root.resolve(id + ".json"), profile, StandardCharsets.UTF_8);
    }

    /** 轮询 run 详情至终态（上限 ~60s）。 */
    private com.fasterxml.jackson.databind.JsonNode awaitRun(String runId) throws Exception {
        for (int i = 0; i < 300; i++) {
            var res = Api.call(port, client, "GET",
                    "/api/backtest/guardian/runs/" + runId);
            if (res.get("status").asInt() == 200) {
                String runStatus = res.at("/body/status").asText();
                if (Set.of("succeeded", "failed", "cancelled", "interrupted")
                        .contains(runStatus)) {
                    return res.get("body");
                }
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("run " + runId + " 未在 60s 内终态");
    }
}
