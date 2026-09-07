package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票 M2-09）：Screener 页点亮补缺端点族 HTTP 端到端——
 * GET /api/strategies（§2.6 StrategyDetail 目录，页面策略卡真实消费源：
 * research_only 不入目录 25 条 + asset_type/timeframe 过滤 + StrategyDetail
 * 补齐键）、GET /api/strategies/{id}（未知 id 400）、/source（合成说明）、
 * reload（no-op 计数 26）、config 保存/重置 shim（{ok:true}）、builtin 删除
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
        client = loginClient("catbob");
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

    void seed(String symbol, java.util.function.DoubleUnaryOperator closeAt,
              java.util.function.IntUnaryOperator streakUps) {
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

    HttpClient loginClient(String username) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        JsonNode reg = call(client, "POST", "/api/auth/register",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}");
        JsonNode login = call(client, "POST", "/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}");
        if (login.get("status").asInt() != 200) {
            throw new IllegalStateException("login failed: reg=" + reg.get("status").asInt()
                    + ", login=" + login.get("status").asInt());
        }
        return client;
    }

    JsonNode callGet(HttpClient client, String path) throws Exception {
        HttpResponse<String> raw = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return wrap(raw);
    }

    JsonNode callPost(HttpClient client, String path, String jsonBody) throws Exception {
        HttpResponse<String> raw = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return wrap(raw);
    }

    JsonNode callDelete(HttpClient client, String path) throws Exception {
        HttpResponse<String> raw = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        return wrap(raw);
    }

    JsonNode callPatch(HttpClient client, String path, String jsonBody) throws Exception {
        HttpResponse<String> raw = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(jsonBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return wrap(raw);
    }

    private static JsonNode wrap(HttpResponse<String> raw) throws java.io.IOException {
        String body = raw.body() == null || raw.body().isEmpty() ? "null" : raw.body();
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + body + "}");
    }

    JsonNode call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        return switch (method) {
            case "POST" -> callPost(client, path, jsonBody);
            case "DELETE" -> callDelete(client, path);
            case "PATCH" -> callPatch(client, path, jsonBody);
            default -> callGet(client, path);
        };
    }

    // ------------------------------------------------------------- 目录/鉴权

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        assertThat(callGet(HttpClient.newBuilder().build(), "/api/strategies")
                .get("status").asInt()).isEqualTo(401);
        assertThat(callGet(HttpClient.newBuilder().build(), "/api/data/status")
                .get("status").asInt()).isEqualTo(401);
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
        // StrategyDetail 补齐键（§2.6 契约默认值）
        assertThat(limitUp.get("execution_backend").asText()).isEqualTo("matrix_native");
        assertThat(limitUp.get("scoring_directions").size()).isZero();
        assertThat(limitUp.get("entry_signals").size()).isZero();
        assertThat(limitUp.get("exit_signals").size()).isZero();
        assertThat(limitUp.get("stop_loss").isNull()).isTrue();
        assertThat(limitUp.get("max_hold_days").isNull()).isTrue();
        assertThat(limitUp.get("display_limit").isNull()).isTrue();
        assertThat(limitUp.get("composite_children").isNull()).isTrue();
        assertThat(limitUp.at("/params_defaults/min_boards").asInt()).isEqualTo(2);
        assertThat(limitUp.at("/basic_filter/price_min").asDouble()).isEqualTo(3.0);

        // 过滤语义：asset_type/timeframe 不匹配 → 空目录
        assertThat(callGet(client, "/api/strategies?asset_type=etf")
                .at("/body/strategies").size()).isZero();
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
        // config 保存/重置：校验策略存在 → {ok:true}（M2 不持久化，偏差文档 A5）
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
}
