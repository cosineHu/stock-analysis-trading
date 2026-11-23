package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntUnaryOperator;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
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
 * S1（票 M2-09）：Screener 页点亮补缺端点族 HTTP 端到端——
 * GET /api/strategies（§2.6 StrategyDetail 目录，页面策略卡真实消费源：
 * research_only 不入目录 25 条 + asset_type/timeframe 过滤 + StrategyDetail
 * 补齐键）、GET /api/strategies/{id}（未知 id 400）、/source（合成说明）、
 * reload（no-op 计数 26）、config 保存/重置（§二十七真持久化）、builtin 删除
 * fail-closed 400、GET /api/data/status（enriched 真实统计 + 其余表位 null +
 * 冷启动降级）。未登录 401。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StrategyCatalogApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("strategy-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.data.fuyao.base-url", () -> "http://127.0.0.1:1");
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

    static final List<LocalDate> DAYS = tradingDays();
    static final LocalDate FIRST = DAYS.get(0);
    static final LocalDate LAST = DAYS.get(DAYS.size() - 1);

    static final String STREAK_SYMBOL = "600001.SH";   // 末 2 日 1/2 板（贯通链命中连板策略）
    static final String PLAIN_A = "000001.SZ";
    static final String PLAIN_B = "300001.SZ";

    HttpClient client;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        client = Api.loginClient(port, "catbob");
    }

    static List<LocalDate> tradingDays() {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = LocalDate.of(2026, 7, 1);   // 周三开始
        while (days.size() < 6) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    /** enriched 直写种子：3 标的 × 6 交易日（STREAK_SYMBOL 末 2 日 1/2 板）。 */
    void seedEnriched() {
        seed(STREAK_SYMBOL, i -> i >= DAYS.size() - 1 ? 10.0 * Math.pow(1.1, i - (DAYS.size() - 2)) : 10.0,
                i -> i >= DAYS.size() - 1 ? i - (DAYS.size() - 2) : 0);
        seed(PLAIN_A, i -> 8.0 + i * 0.02, i -> 0);
        seed(PLAIN_B, i -> 15.0 + i * 0.05, i -> 0);
    }

    void seed(String symbol, DoubleUnaryOperator closeAt,
              IntUnaryOperator streakUps) {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= DAYS.size(); i++) {
            LocalDate date = DAYS.get(i - 1);
            double close = closeAt.applyAsDouble(i);
            int streak = streakUps.applyAsInt(i);
            double high = streak > 0 ? close : close * 1.01;
            KlineRow raw = new KlineRow(symbol, date, close * 0.995, high, close * 0.99,
                    close, 1_000_000.0, 5e8);
            rows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(streak, 0))
                    .turnoverRate(5.0)
                    .build());
        }
        enrichedRepository.upsert(rows);
    }

    /** HTTP 面收拢 testsupport.Api（票 M6-01）。 */
    JsonNode callGet(HttpClient client, String path) throws Exception {
        return Api.call(port, client, "GET", path);
    }

    JsonNode callPost(HttpClient client, String path, String jsonBody) throws Exception {
        return Api.call(port, client, "POST", path, jsonBody);
    }

    JsonNode callDelete(HttpClient client, String path) throws Exception {
        return Api.call(port, client, "DELETE", path);
    }

    JsonNode callPatch(HttpClient client, String path, String jsonBody) throws Exception {
        return Api.call(port, client, "PATCH", path, jsonBody);
    }

    // ------------------------------------------------------------- 目录/鉴权

    /**
     * 用户体系 v2 契约反转：/api/data/status 为公共只读面（匿名 200，
     * docs/user-system.md 公共矩阵）；/api/strategies 仍认证。
     */
    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        assertThat(callGet(HttpClient.newBuilder().build(), "/api/strategies")
                .get("status").asInt()).isEqualTo(401);
        assertThat(callGet(HttpClient.newBuilder().build(), "/api/data/status")
                .get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void strategiesListShapeAndFilters() throws Exception {
        JsonNode resp = callGet(client, "/api/strategies");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode strategies = resp.at("/body/strategies");
        // TSP 同语义：research_only 不入目录（26 注册 − factor_rank_research = 25）
        assertThat(strategies.size()).isEqualTo(25);
        assertThat(resp.at("/body/load_errors").size()).isZero();

        JsonNode limitUp = null;
        for (JsonNode s : strategies) {
            if ("consecutive_limit_ups".equals(s.get("id").asText())) {
                limitUp = s;
            }
        }
        assertThat(limitUp).isNotNull();
        // Screener 页消费键：id/name/description/source/timeframes/asset_types
        assertThat(limitUp.get("name").asText()).isEqualTo("连板股");
        assertThat(limitUp.get("source").asText()).isEqualTo("builtin");
        assertThat(limitUp.get("timeframes").get(0).asText()).isEqualTo("1d");
        assertThat(limitUp.get("asset_types").get(0).asText()).isEqualTo("stock");
        assertThat(limitUp.get("execution_backend").asText()).isEqualTo("matrix_native");
        // META 展示面接线（checkpoint §二十八）：连板股真值（上游 seeds 对偶）
        assertThat(limitUp.get("tags").toString()).isEqualTo("[\"涨停\",\"连板\"]");
        assertThat(limitUp.get("entry_signals").toString()).isEqualTo("[\"signal_limit_up\"]");
        assertThat(limitUp.get("exit_signals").size()).isZero();
        assertThat(limitUp.get("stop_loss").asDouble()).isEqualTo(-0.05);
        assertThat(limitUp.get("max_hold_days").asInt()).isEqualTo(5);
        assertThat(limitUp.get("display_limit").asInt()).isEqualTo(100);
        assertThat(limitUp.at("/scoring/consecutive_limit_ups").asDouble()).isEqualTo(0.5);
        assertThat(limitUp.get("scoring_directions").size()).isZero();
        assertThat(limitUp.get("composite_children").isNull()).isTrue();
        assertThat(limitUp.at("/params_defaults/min_boards").asInt()).isEqualTo(2);
        assertThat(limitUp.at("/basic_filter/price_min").asDouble()).isEqualTo(3.0);

        // 过滤语义：asset_type/timeframe 不匹配 → 空目录；
        // asset_type=etf → 13 只 META 声明 etf-capable（checkpoint §三十五翻面）
        assertThat(callGet(client, "/api/strategies?asset_type=etf")
                .at("/body/strategies").size()).isEqualTo(13);
        assertThat(callGet(client, "/api/strategies?asset_type=index")
                .at("/body/strategies").size()).isZero();
        assertThat(callGet(client, "/api/strategies?timeframe=1d")
                .at("/body/strategies").size()).isEqualTo(25);
        assertThat(callGet(client, "/api/strategies?timeframe=1m")
                .at("/body/strategies").size()).isZero();
        assertThat(callGet(client, "/api/strategies?asset_type=stock&timeframe=1d")
                .at("/body/strategies").size()).isEqualTo(25);
    }

    @Test
    @Order(3)
    void strategyDetailAndSource() throws Exception {
        JsonNode resp = callGet(client, "/api/strategies/consecutive_limit_ups");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/id").asText()).isEqualTo("consecutive_limit_ups");
        assertThat(resp.at("/body/params").size()).isPositive();

        JsonNode unknown = callGet(client, "/api/strategies/no_such_strategy");
        assertThat(unknown.get("status").asInt()).isEqualTo(400);
        assertThat(unknown.at("/body/errCode").asText()).isEqualTo("STRATEGY-001");

        // research_only 不入目录 → 目录外无详情面（TSP 同语义，偏差文档 A4）
        JsonNode research = callGet(client, "/api/strategies/factor_rank_research");
        assertThat(research.get("status").asInt()).isEqualTo(400);
        assertThat(research.at("/body/errCode").asText()).isEqualTo("STRATEGY-001");

        JsonNode source = callGet(client, "/api/strategies/consecutive_limit_ups/source");
        assertThat(source.get("status").asInt()).isEqualTo(200);
        assertThat(source.at("/body/source").asText()).isEqualTo("builtin");
        assertThat(source.at("/body/code").asText()).contains("consecutive_limit_ups");
    }

    @Test
    @Order(4)
    void configShimsReloadAndBuiltinDelete() throws Exception {
        // config 保存/重置：真持久化（§二十七撤 A5 shim）→ {ok:true}（形状不变）
        JsonNode save = callPost(client, "/api/strategies/config",
                "{\"strategy_id\":\"consecutive_limit_ups\",\"overrides\":{\"min_boards\":3}}");
        assertThat(save.get("status").asInt()).isEqualTo(200);
        assertThat(save.at("/body/ok").asBoolean()).isTrue();

        JsonNode patch = callPatch(client, "/api/strategies/config",
                "{\"strategy_id\":\"consecutive_limit_ups\",\"overrides\":{\"min_boards\":1}}");
        assertThat(patch.at("/body/ok").asBoolean()).isTrue();

        JsonNode reset = callDelete(client, "/api/strategies/config/consecutive_limit_ups");
        assertThat(reset.at("/body/ok").asBoolean()).isTrue();

        // 缺 strategy_id fail-closed 400（非 NPE 500）
        JsonNode missing = callPost(client, "/api/strategies/config", "{\"overrides\":{}}");
        assertThat(missing.get("status").asInt()).isEqualTo(400);
        assertThat(missing.at("/body/errCode").asText()).isEqualTo("STRATEGY-001");

        // 未知策略 fail-closed 400
        JsonNode unknown = callPost(client, "/api/strategies/config",
                "{\"strategy_id\":\"no_such_strategy\",\"overrides\":{}}");
        assertThat(unknown.get("status").asInt()).isEqualTo(400);
        assertThat(unknown.at("/body/errCode").asText()).isEqualTo("STRATEGY-001");

        // reload：编译期内置注册表 no-op 计数（26）
        JsonNode reload = callPost(client, "/api/strategies/reload", "{}");
        assertThat(reload.get("status").asInt()).isEqualTo(200);
        assertThat(reload.at("/body/ok").asBoolean()).isTrue();
        assertThat(reload.at("/body/count").asInt()).isEqualTo(26);

        // builtin 删除 fail-closed
        JsonNode del = callDelete(client, "/api/strategies/consecutive_limit_ups");
        assertThat(del.get("status").asInt()).isEqualTo(400);
        assertThat(del.at("/body/errCode").asText()).isEqualTo("STRATEGY-002");
    }

    @Test
    @Order(5)
    void dataStatusEnrichedStats() throws Exception {
        JsonNode resp = callGet(client, "/api/data/status");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode enriched = resp.at("/body/enriched");
        assertThat(enriched.get("latest_date").asText()).isEqualTo(LAST.toString());
        assertThat(enriched.get("earliest_date").asText()).isEqualTo(FIRST.toString());
        assertThat(enriched.get("trading_days").asInt()).isEqualTo(DAYS.size());
        assertThat(enriched.get("rows").asInt()).isEqualTo(3 * DAYS.size());
        assertThat(enriched.get("symbols_covered").asInt()).isEqualTo(3);
        // M2 仅 enriched 真实：其余表位 null、storage 仅 enriched 两项非零
        assertThat(resp.at("/body/daily").isNull()).isTrue();
        assertThat(resp.at("/body/minute").isNull()).isTrue();
        assertThat(resp.at("/body/instruments").isNull()).isTrue();
        assertThat(resp.at("/body/financials").isNull()).isTrue();
        assertThat(resp.at("/body/storage/enriched_files").asInt()).isEqualTo(DAYS.size());
        // 两位小数舍入下小种子可能落在 0.00——非负断言（键存在且为数值即达意）
        assertThat(resp.at("/body/storage/enriched_size_mb").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(resp.at("/body/storage/daily_files").asInt()).isZero();
    }

    @Test
    @Order(6)
    void dataStatusColdStartDegrades() throws Exception {
        Path enrichedDir = dataDir.resolve("kline_daily_enriched");
        Path backup = dataDir.resolve("kline_daily_enriched.coldstart-bak");
        Files.move(enrichedDir, backup);
        try {
            JsonNode resp = callGet(client, "/api/data/status");
            assertThat(resp.get("status").asInt()).isEqualTo(200);
            assertThat(resp.at("/body/enriched").isNull()).isTrue();
            assertThat(resp.at("/body/storage/enriched_files").asInt()).isZero();
            assertThat(resp.at("/body/storage/enriched_size_mb").asDouble()).isZero();
        } finally {
            Files.move(backup, enrichedDir);
        }
        // 还原校验：统计恢复
        assertThat(callGet(client, "/api/data/status")
                .at("/body/enriched/symbols_covered").asInt()).isEqualTo(3);
    }

    @Test
    @Order(7)
    void catalogIdFeedsRunPresetChain() throws Exception {
        // 贯通链：目录条目 id → 票07 run_preset 同源可运行（Screener 页主路径：
        // 列表加载 → 点击策略卡片 → 结果表格），证明新目录端点与运行链同源。
        JsonNode run = callPost(client, "/api/screener/run_preset",
                "{\"strategy_id\":\"consecutive_limit_ups\",\"pool\":null,\"as_of\":null,"
                        + "\"ext_columns\":null,\"asset_type\":\"stock\",\"timeframe\":\"1d\"}");
        assertThat(run.get("status").asInt()).isEqualTo(200);
        assertThat(run.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        assertThat(run.at("/body/total").asInt()).isEqualTo(1);
        assertThat(run.at("/body/rows/0/symbol").asText()).isEqualTo(STREAK_SYMBOL);
        assertThat(run.at("/body/rows/0/consecutive_limit_ups").asInt()).isEqualTo(2);
    }

    /**
     * M105：{@code POST /api/strategies/run-all} 此前零覆盖。
     *
     * <p>{@code StrategyWriteSurfaceFlowTest} 的类注释写「e2e 与各自 FlowTest 已有
     * 覆盖」，实际核查发现：e2e 跑的是 {@code /api/screener/run_all}（明细面），
     * 与 {@code /api/strategies/run-all}（摘要面）是**两个不同端点**——后者从来
     * 没被任何测试或 e2e 调用过。注释的乐观估计掩盖了真实缺口。
     *
     * <p>本测试锁两件：① 响应是**摘要**形状（{@code results[strategyId] =
     * {total, as_of}}，不含 rows——明细走 screener/run_all）；② 目录里的策略
     * 都出现在结果里（不是只跑一两个）。数据面只有 3 只标的 40 天，扫描很快。
     */
    @Test
    @Order(8)
    void runAllReturnsSummaryForEveryCatalogStrategy() throws Exception {
        JsonNode resp = callPost(client, "/api/strategies/run-all", "{}");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/as_of").asText()).isEqualTo(LAST.toString());

        JsonNode results = resp.at("/body/results");
        assertThat(results.isObject()).isTrue();
        // 目录 25 条（research_only 不入目录）——run-all 逐条回摘要
        assertThat(results.size()).as("results=%s", results).isEqualTo(25);
        assertThat(results.has("consecutive_limit_ups")).isTrue();

        // 摘要形状：只有 total / as_of，**没有 rows**（明细在 screener/run_all）
        JsonNode summary = results.get("consecutive_limit_ups");
        assertThat(summary.has("total")).isTrue();
        assertThat(summary.has("as_of")).isTrue();
        assertThat(summary.has("rows")).as("run-all 是摘要面，不该回明细行").isFalse();
        // 真实数据面：连板股在 LAST 日命中 1 只（与 run_preset 同源结果一致）
        assertThat(summary.get("total").asInt()).isEqualTo(1);
    }
}
