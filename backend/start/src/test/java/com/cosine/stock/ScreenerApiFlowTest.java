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
import org.springframework.jdbc.core.JdbcTemplate;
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
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntUnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * S1（票 M2-07）：screener 两阶段编排 + 端点族 HTTP 端到端。
 * 种子 7 标的 × 36 交易日 enriched（1 连板序列股 / 1 数据缺口标的 / 1 低价标的
 * ——preset 初筛剔除而 /run 条件路径可见 / 若干普通标的）→ 九端点逐一断言：
 * strategies 目录（TSP presets 形状，25 条 = 26 − research_only）、run（最小条件
 * DSL，无 basic_filter 粗滤——TSP 同语义 + order_by/limit + 形状）、run_preset
 * （连板策略命中）、run_all（25 适用策略 summary）、cached 三读（run 与缓存一致、
 * today_ever 并集、strategy_ids_by_symbol 仅各策略最新一次、无快照空形）、
 * market-snapshot（全标的含低价标的、缺口标的按日出入）、limit-ladder（连板分层
 * + direction=down）、enriched 缺失降级（单日缺分区 + 冷启动全目录缺席）、
 * 双用户缓存隔离。未登录 401。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScreenerApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("screener-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        // 票 M2-08：估值刷新路径封死到不可达本地端口——测试不触外网 fuyao，
        // refreshAsync/refresh 走连接拒绝快速失败（异常被吞/中止，属预期降级）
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

    @Autowired
    JdbcTemplate jdbc;

    static final List<LocalDate> DAYS = tradingDays();
    static final LocalDate LAST = DAYS.get(DAYS.size() - 1);        // 第 36 交易日（连板第 3 板）
    static final LocalDate DAY34 = DAYS.get(33);
    static final LocalDate DAY30 = DAYS.get(29);
    static final LocalDate NO_DATA_DAY = LocalDate.of(2020, 1, 5);  // 无任何分区的过去日

    static final String LIMIT_STREAK_3 = "600001.SH";   // 连板序列（末 3 日 1/2/3 板）
    static final String LIMIT_STREAK_1 = "000001.SZ";   // 仅末日 1 板
    static final String GAP_SYMBOL = "600002.SH";       // 缺口标的（末 6 个交易日无行）
    static final String CHEAP_SYMBOL = "000005.SZ";     // 低价（< 3 元）→ preset 初筛剔除，/run 可见

    HttpClient bob;
    HttpClient carl;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        bob = loginClient("scrbob");
        carl = loginClient("scrcarl");
    }

    static List<LocalDate> tradingDays() {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = LocalDate.of(2026, 6, 1);   // 周一开始
        while (days.size() < 36) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    /**
     * enriched 直写种子（Parquet 回环）：close 函数 + 连板计数 + 在场天数参数化；
     * raw == adjusted（无复权因子），涨停日 high = close（锁板形态）。
     */
    void seedEnriched() {
        seed(LIMIT_STREAK_3, DAYS.size(), i -> {
            if (i == 34) {
                return 11.0;
            }
            if (i == 35) {
                return 12.1;
            }
            if (i == 36) {
                return 13.31;
            }
            return 10.0;
        }, i -> i >= 34 ? i - 33 : 0, 8e8);
        seed(LIMIT_STREAK_1, DAYS.size(), i -> i == 36 ? 22.0 : 20.0,
                i -> i == 36 ? 1 : 0, 5e8);
        seed("000002.SZ", DAYS.size(), i -> 8.0 + i * 0.02, i -> 0, 3e8);
        seed("300001.SZ", DAYS.size(), i -> 15.0 + i * 0.05, i -> 0, 6e8);
        seed("600003.SH", DAYS.size(), i -> 40.0 + i * 0.3, i -> 0, 9e8);
        seed(CHEAP_SYMBOL, DAYS.size(), i -> 1.0 + i * 0.01, i -> 0, 4e8);
        seed(GAP_SYMBOL, 30, i -> 10.0 + i * 0.05, i -> 0, 5e8);   // 缺末 6 日
    }

    void seed(String symbol, int presentDays, DoubleUnaryOperator closeAt,
              IntUnaryOperator streakUps, double amount) {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= presentDays; i++) {
            LocalDate date = DAYS.get(i - 1);
            double close = closeAt.applyAsDouble(i);
            int streak = streakUps.applyAsInt(i);
            double high = streak > 0 ? close : close * 1.01;
            KlineRow raw = new KlineRow(symbol, date, close * 0.995, high, close * 0.99,
                    close, 1_000_000.0 + i * 1000.0, amount + i * 1e5);
            rows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(streak, 0))
                    .turnoverRate(5.0)
                    .build());
        }
        enrichedRepository.upsert(rows);
    }

    HttpClient loginClient(String username) throws Exception {
        HttpClient client = client();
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

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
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

    JsonNode callPost(String path, String jsonBody) throws Exception {
        return callPost(bob, path, jsonBody);
    }

    JsonNode callGet(String path) throws Exception {
        return callGet(bob, path);
    }

    private static JsonNode wrap(HttpResponse<String> raw) throws java.io.IOException {
        String body = raw.body() == null || raw.body().isEmpty() ? "null" : raw.body();
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + body + "}");
    }

    JsonNode call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        return "POST".equals(method) ? callPost(client, path, jsonBody) : callGet(client, path);
    }

    /** 在策略目录中取条目。 */
    JsonNode preset(JsonNode strategiesBody, String id) {
        for (JsonNode p : strategiesBody.at("/body/presets")) {
            if (id.equals(p.get("id").asText())) {
                return p;
            }
        }
        return null;
    }

    // ------------------------------------------------------------- 目录/鉴权

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        assertThat(callGet(client(), "/api/screener/strategies").get("status").asInt()).isEqualTo(401);
        assertThat(callGet(client(), "/api/screener/cached").get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void strategiesCatalogShape() throws Exception {
        JsonNode resp = callGet("/api/screener/strategies");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode presets = resp.at("/body/presets");
        // TSP 同语义：research_only 不入目录（26 注册 − factor_rank_research = 25）
        assertThat(presets.size()).isEqualTo(25);
        assertThat(resp.at("/body/load_errors").size()).isZero();
        assertThat(preset(resp, "factor_rank_research")).isNull();

        JsonNode limitUp = preset(resp, "consecutive_limit_ups");
        assertThat(limitUp).isNotNull();
        assertThat(limitUp.get("name").asText()).isEqualTo("连板股");
        assertThat(limitUp.get("source").asText()).isEqualTo("builtin");
        assertThat(limitUp.get("execution_backend").asText()).isEqualTo("matrix_native");
        assertThat(limitUp.get("timeframes").get(0).asText()).isEqualTo("1d");
        assertThat(limitUp.get("research_only").asBoolean()).isFalse();
        // basic_filter = TSP DEFAULT_BASIC_FILTER 共同核心（初筛同源）
        assertThat(limitUp.at("/basic_filter/price_min").asDouble()).isEqualTo(3.0);
        assertThat(limitUp.at("/basic_filter/amount_min").asDouble()).isEqualTo(0.2e8);
        assertThat(limitUp.at("/basic_filter/exclude_st").asBoolean()).isTrue();
        // params 定义 + defaults（min_boards 默认 2）
        JsonNode minBoards = null;
        for (JsonNode p : limitUp.get("params")) {
            if ("min_boards".equals(p.get("id").asText())) {
                minBoards = p;
            }
        }
        assertThat(minBoards).isNotNull();
        assertThat(minBoards.get("type").asText()).isEqualTo("int");
        assertThat(minBoards.get("default").asInt()).isEqualTo(2);
        assertThat(minBoards.has("min")).isTrue();
        assertThat(limitUp.at("/params_defaults/min_boards").asInt()).isEqualTo(2);
        assertThat(limitUp.get("limit").asInt()).isEqualTo(100);
    }

    // ------------------------------------------------------------- 空缓存形

    @Test
    @Order(3)
    void cachedEndpointsEmptyBeforeAnyRun() throws Exception {
        JsonNode cached = callGet("/api/screener/cached");
        assertThat(cached.get("status").asInt()).isEqualTo(200);
        assertThat(cached.at("/body/as_of").isNull()).isTrue();
        assertThat(cached.at("/body/results").size()).isZero();
        assertThat(cached.at("/body/updated_at").isNull()).isTrue();

        JsonNode summary = callGet("/api/screener/cached-summary");
        assertThat(summary.get("status").asInt()).isEqualTo(200);
        assertThat(summary.at("/body/as_of").isNull()).isTrue();
        assertThat(summary.at("/body/results").size()).isZero();

        JsonNode single = callGet("/api/screener/cached-result/consecutive_limit_ups");
        assertThat(single.get("status").asInt()).isEqualTo(200);
        assertThat(single.at("/body/result").isNull()).isTrue();
        assertThat(single.at("/body/today_ever_rows").isNull()).isTrue();
        assertThat(single.at("/body/strategy_ids_by_symbol").size()).isZero();
    }

    // ------------------------------------------------------------- run_preset

    @Test
    @Order(4)
    void runPresetHitsLimitStreakStrategy() throws Exception {
        JsonNode resp = callPost("/api/screener/run_preset", """
                {"strategy_id":"consecutive_limit_ups","as_of":null,"ext_columns":null,
                 "asset_type":"stock","timeframe":"1d"}
                """);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        // ScreenerResult 契约形状五键齐备
        assertThat(body.has("as_of")).isTrue();
        assertThat(body.has("strategy")).isTrue();
        assertThat(body.has("rows")).isTrue();
        assertThat(body.has("total")).isTrue();
        assertThat(body.has("elapsed_ms")).isTrue();
        assertThat(body.get("strategy").asText()).isEqualTo("consecutive_limit_ups");
        assertThat(body.get("as_of").asText()).isEqualTo(LAST.toString());
        assertThat(body.get("total").asInt()).isEqualTo(1);
        assertThat(body.get("elapsed_ms").asLong()).isGreaterThanOrEqualTo(0);
        JsonNode row = body.get("rows").get(0);
        assertThat(row.get("symbol").asText()).isEqualTo(LIMIT_STREAK_3);
        assertThat(row.get("close").asDouble()).isEqualTo(13.31);
        assertThat(row.get("consecutive_limit_ups").asInt()).isEqualTo(3);
        assertThat(row.get("date").asText()).isEqualTo(LAST.toString());

        // timeframe fail-closed（引擎仅日线）
        JsonNode minute = callPost("/api/screener/run_preset", """
                {"strategy_id":"consecutive_limit_ups","timeframe":"1m","asset_type":"stock"}
                """);
        assertThat(minute.get("status").asInt()).isEqualTo(400);
        assertThat(minute.at("/body/errCode").asText()).isEqualTo("SCREENER-006");

        // 未知策略 fail-closed
        JsonNode unknown = callPost("/api/screener/run_preset",
                "{\"strategy_id\":\"no_such_strategy\",\"asset_type\":\"stock\",\"timeframe\":\"1d\"}");
        assertThat(unknown.get("status").asInt()).isEqualTo(400);
        assertThat(unknown.at("/body/errCode").asText()).isEqualTo("SCREENER-001");

        // asset_type=etf fail-closed（etf 数据面 M2 未接线，不静默返回股票数据）
        JsonNode etf = callPost("/api/screener/run_preset",
                "{\"strategy_id\":\"consecutive_limit_ups\",\"asset_type\":\"etf\",\"timeframe\":\"1d\"}");
        assertThat(etf.get("status").asInt()).isEqualTo(400);
        assertThat(etf.at("/body/errCode").asText()).isEqualTo("SCREENER-007");
    }

    // ------------------------------------------------------------- run（DSL）

    @Test
    @Order(5)
    void runConditionsMinimalDsl() throws Exception {
        // TSP 同语义：/run 不套 preset 的 basic_filter——close > 0 = 全部在场标的
        // （6 行：低价 000005 在列；缺口 600002 当日无行）
        JsonNode all = callPost("/api/screener/run", """
                {"conditions":["close > 0"],"limit":30,"asset_type":"stock"}
                """);
        assertThat(all.get("status").asInt()).isEqualTo(200);
        assertThat(all.at("/body/total").asInt()).isEqualTo(6);
        assertThat(all.at("/body/strategy").isNull()).isTrue();
        JsonNode rows = all.at("/body/rows");
        assertThat(rows.size()).isEqualTo(6);
        List<String> symbols = new ArrayList<>();
        rows.forEach(r -> symbols.add(r.get("symbol").asText()));
        assertThat(symbols).contains("600001.SH", "000001.SZ", "000002.SZ", "300001.SZ",
                "600003.SH", CHEAP_SYMBOL).doesNotContain(GAP_SYMBOL);
        // 行透出全列（指标列/换手率有值——非永真的 has 断言）
        assertThat(rows.get(0).get("rsi_14")).isNotNull();
        assertThat(rows.get(0).get("turnover_rate")).isNotNull();

        // 低价标的在 /run 条件路径可见（preset 初筛下不可见）：close < 3 → 仅 000005.SZ
        JsonNode cheap = callPost("/api/screener/run",
                "{\"conditions\":[\"close < 3\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(cheap.at("/body/total").asInt()).isEqualTo(1);
        assertThat(cheap.at("/body/rows/0/symbol").asText()).isEqualTo(CHEAP_SYMBOL);

        // 阈值条件：末日 close > 20 → 000001.SZ(22.0) 与 600003.SH(50.8)
        JsonNode above20 = callPost("/api/screener/run",
                "{\"conditions\":[\"close > 20\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(above20.at("/body/total").asInt()).isEqualTo(2);

        // order_by + limit：close 降序前 3 = 600003(50.8)/000001(22.0)/300001(16.8)
        JsonNode ordered = callPost("/api/screener/run", """
                {"conditions":["close > 0"],"order_by":"close:desc","limit":3,"asset_type":"stock"}
                """);
        assertThat(ordered.at("/body/total").asInt()).isEqualTo(3);
        assertThat(ordered.at("/body/rows/0/symbol").asText()).isEqualTo("600003.SH");
        assertThat(ordered.at("/body/rows/0/close").asDouble()).isEqualTo(50.8);
        assertThat(ordered.at("/body/rows/2/symbol").asText()).isEqualTo("300001.SZ");

        // 空条件 → 0 行（TSP 同语义，不透出全候选）
        JsonNode empty = callPost("/api/screener/run",
                "{\"conditions\":[],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(empty.get("status").asInt()).isEqualTo(200);
        assertThat(empty.at("/body/total").asInt()).isZero();
        assertThat(empty.at("/body/rows").size()).isZero();

        // 非法条件 / 未知列 fail-closed
        JsonNode badOp = callPost("/api/screener/run",
                "{\"conditions\":[\"close ~~ 5\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(badOp.get("status").asInt()).isEqualTo(400);
        assertThat(badOp.at("/body/errCode").asText()).isEqualTo("SCREENER-003");
        JsonNode badColumn = callPost("/api/screener/run",
                "{\"conditions\":[\"no_such_column > 5\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(badColumn.get("status").asInt()).isEqualTo(400);
        JsonNode badOrderBy = callPost("/api/screener/run",
                "{\"conditions\":[\"close > 0\"],\"order_by\":\"nope:desc\",\"limit\":5,\"asset_type\":\"stock\"}");
        assertThat(badOrderBy.get("status").asInt()).isEqualTo(400);
        assertThat(badOrderBy.at("/body/errCode").asText()).isEqualTo("SCREENER-004");
    }

    // ------------------------------------------------------------- run_all

    @Test
    @Order(6)
    void runAllSerialSummary() throws Exception {
        JsonNode resp = callPost("/api/screener/run_all", """
                {"as_of":"%s","strategy_ids":null,"asset_type":"stock","timeframe":"1d",
                 "summary_only":true}
                """.formatted(LAST));
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        JsonNode results = resp.at("/body/results");
        // 26 注册 − factor_rank_research（research_only 无默认参数不适用批量）= 25
        assertThat(results.size()).isEqualTo(25);
        assertThat(results.has("consecutive_limit_ups")).isTrue();
        assertThat(results.at("/consecutive_limit_ups/total").asInt()).isEqualTo(1);
        assertThat(results.at("/consecutive_limit_ups/as_of").asText()).isEqualTo(LAST.toString());
        // 每个策略 summary 都对齐批量 as_of（非永真的 total>=0 断言）
        results.forEach(s -> assertThat(s.get("as_of").asText()).isEqualTo(LAST.toString()));

        // 指定 strategy_ids 子集
        JsonNode subset = callPost("/api/screener/run_all", """
                {"as_of":"%s","strategy_ids":["consecutive_limit_ups"],
                 "asset_type":"stock","timeframe":"1d","summary_only":true}
                """.formatted(LAST));
        assertThat(subset.at("/body/results").size()).isEqualTo(1);
    }

    // ------------------------------------------------- market-snapshot / 梯队

    @Test
    @Order(7)
    void marketSnapshotAggregatesWholeMarket() throws Exception {
        JsonNode resp = callGet("/api/screener/market-snapshot");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        JsonNode rows = resp.at("/body/rows");
        // 全标的口径（无初筛过滤）：6 个在场标的（含低价 000005），缺口标的当日无行
        assertThat(rows.size()).isEqualTo(6);
        JsonNode streakRow = null;
        boolean hasGap = false;
        for (JsonNode row : rows) {
            String symbol = row.get("symbol").asText();
            if (LIMIT_STREAK_3.equals(symbol)) {
                streakRow = row;
            }
            if (GAP_SYMBOL.equals(symbol)) {
                hasGap = true;
            }
        }
        assertThat(hasGap).isFalse();
        assertThat(streakRow).isNotNull();
        assertThat(streakRow.get("consecutive_limit_ups").asInt()).isEqualTo(3);
        assertThat(streakRow.get("close").asDouble()).isEqualTo(13.31);
        assertThat(streakRow.get("change_pct").asDouble()).isCloseTo(0.1, within(0.001));
        assertThat(streakRow.get("turnover_rate").asDouble()).isEqualTo(5.0);
        assertThat(streakRow.get("volume").asDouble()).isPositive();
        // MarketSnapshotRow 契约字段（name 无名称源 → null 保留）
        assertThat(streakRow.has("name")).isTrue();
        assertThat(streakRow.get("name").isNull()).isTrue();

        // 显式 as_of 回看缺口标的仍在场的交易日
        JsonNode past = callGet("/api/screener/market-snapshot?as_of=" + DAY30);
        assertThat(past.at("/body/as_of").asText()).isEqualTo(DAY30.toString());
        assertThat(past.at("/body/rows").size()).isEqualTo(7);   // 含 600002.SH
    }

    @Test
    @Order(8)
    void limitLadderTiersByStreak() throws Exception {
        JsonNode resp = callGet("/api/screener/limit-ladder");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        JsonNode tiers = resp.at("/body/tiers");
        assertThat(tiers.size()).isEqualTo(2);   // 3 板一层 + 1 板一层
        assertThat(tiers.get(0).get("boards").asInt()).isEqualTo(3);
        assertThat(tiers.get(0).get("count").asInt()).isEqualTo(1);
        assertThat(tiers.get(0).at("/stocks/0/symbol").asText()).isEqualTo(LIMIT_STREAK_3);
        assertThat(tiers.get(1).get("boards").asInt()).isEqualTo(1);
        assertThat(tiers.get(1).at("/stocks/0/symbol").asText()).isEqualTo(LIMIT_STREAK_1);
        assertThat(resp.at("/body/counts/up").asInt()).isEqualTo(2);
        assertThat(resp.at("/body/counts/down").asInt()).isEqualTo(0);

        // ext_columns 附加进层内 stock 行
        JsonNode withExt = callGet("/api/screener/limit-ladder?ext_columns=turnover_rate");
        assertThat(withExt.at("/body/tiers/0/stocks/0/turnover_rate").asDouble()).isEqualTo(5.0);

        // direction=down：无连跌 → 空梯队，双向计数照常透出
        JsonNode down = callGet("/api/screener/limit-ladder?direction=down");
        assertThat(down.at("/body/tiers").size()).isZero();
        assertThat(down.at("/body/counts/up").asInt()).isEqualTo(2);
        assertThat(down.at("/body/counts/down").asInt()).isEqualTo(0);

        // 历史 as_of：第 34 交易日 600001 首板
        JsonNode day34 = callGet("/api/screener/limit-ladder?as_of=" + DAY34);
        assertThat(day34.at("/body/tiers").size()).isEqualTo(1);
        assertThat(day34.at("/body/tiers/0/boards").asInt()).isEqualTo(1);
        assertThat(day34.at("/body/tiers/0/stocks/0/symbol").asText()).isEqualTo(LIMIT_STREAK_3);

        // 非法 direction fail-closed
        assertThat(callGet("/api/screener/limit-ladder?direction=sideways")
                .get("status").asInt()).isEqualTo(400);
    }

    // --------------------------------------------- 缓存一致性 / today_ever 并集

    @Test
    @Order(9)
    void cachedMatchesRunAndTodayEverUnion() throws Exception {
        // 再跑一次 preset（同日第二次运行）→ run 与 cached 一致
        JsonNode rerun = callPost("/api/screener/run_preset", """
                {"strategy_id":"consecutive_limit_ups","asset_type":"stock","timeframe":"1d"}
                """);
        assertThat(rerun.at("/body/total").asInt()).isEqualTo(1);

        JsonNode cached = callGet("/api/screener/cached?ext_columns=rsi_14");
        assertThat(cached.get("status").asInt()).isEqualTo(200);
        assertThat(cached.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        assertThat(cached.at("/body/results/consecutive_limit_ups/total").asInt())
                .isEqualTo(rerun.at("/body/total").asInt());
        assertThat(cached.at("/body/results/consecutive_limit_ups/rows").size()).isEqualTo(1);
        assertThat(cached.at("/body/results/consecutive_limit_ups/rows/0/symbol").asText())
                .isEqualTo(LIMIT_STREAK_3);
        assertThat(cached.at("/body/today_ever_matched/consecutive_limit_ups").size()).isEqualTo(1);
        assertThat(cached.at("/body/updated_at").asLong()).isPositive();

        JsonNode single = callGet("/api/screener/cached-result/consecutive_limit_ups");
        assertThat(single.at("/body/result/strategy").asText()).isEqualTo("consecutive_limit_ups");
        assertThat(single.at("/body/result/total").asInt()).isEqualTo(1);
        assertThat(single.at("/body/today_ever_rows").size()).isEqualTo(1);
        assertThat(single.at("/body/today_ever_rows/" + LIMIT_STREAK_3 + "/close").asDouble())
                .isEqualTo(13.31);

        // today_ever 并集：两次不同条件的 custom 运行（{600001} ∪ {000001,300001,600003}）
        assertThat(callPost("/api/screener/run",
                "{\"conditions\":[\"consecutive_limit_ups >= 3\"],\"limit\":30,\"asset_type\":\"stock\"}")
                .at("/body/total").asInt()).isEqualTo(1);
        JsonNode second = callPost("/api/screener/run",
                "{\"conditions\":[\"close > 16\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(second.at("/body/total").asInt()).isEqualTo(3);

        JsonNode custom = callGet("/api/screener/cached-result/custom");
        // 最新一次结果 = 3 行（close>16）；当日曾命中并集 = 6 symbol
        // （close>0 的 6 标的 ⊇ 其余各次 custom 运行命中）
        assertThat(custom.at("/body/result/total").asInt()).isEqualTo(3);
        assertThat(custom.at("/body/today_ever_rows").size()).isEqualTo(6);
        JsonNode bySymbol = custom.at("/body/strategy_ids_by_symbol");
        // 映射基于各策略「最新一次」结果（TSP 语义）：custom 最新一次（close>16）
        // 未命中 600001，故 600001 的策略列表不得含 custom（并集语义下会含——
        // 本断言即该语义的判别器）；consecutive_limit_ups 最新一次命中 600001
        assertThat(bySymbol.get(LIMIT_STREAK_3).toString())
                .contains("consecutive_limit_ups").doesNotContain("custom");
        // custom 最新一次命中的三个 symbol 均映射到 custom
        assertThat(bySymbol.at("/000001.SZ").toString()).contains("custom");
        assertThat(bySymbol.at("/300001.SZ").toString()).contains("custom");
        assertThat(bySymbol.at("/600003.SH").toString()).contains("custom");
        JsonNode allCached = callGet("/api/screener/cached");
        assertThat(allCached.at("/body/today_ever_matched/custom").size()).isEqualTo(6);

        JsonNode summary = callGet("/api/screener/cached-summary");
        assertThat(summary.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        // run_all 已把全部适用策略写入当日缓存（26 − research_only = 25）+ custom
        assertThat(summary.at("/body/results").size()).isEqualTo(26);
        assertThat(summary.at("/body/results").has("consecutive_limit_ups")).isTrue();
        assertThat(summary.at("/body/results").has("custom")).isTrue();
        assertThat(summary.at("/body/today_ever_counts/custom").asInt()).isEqualTo(6);
        assertThat(summary.at("/body/today_ever_counts/consecutive_limit_ups").asInt()).isEqualTo(1);
        assertThat(summary.at("/body/updated_at").asLong()).isPositive();
    }

    // ------------------------------------------------------------- 优雅降级

    @Test
    @Order(10)
    void degradesGracefullyWhenEnrichedMissing() throws Exception {
        // run_preset 指向无分区日期 → 0 行结果（不 500、不落快照）
        JsonNode run = callPost("/api/screener/run_preset", """
                {"strategy_id":"consecutive_limit_ups","as_of":"%s",
                 "asset_type":"stock","timeframe":"1d"}
                """.formatted(NO_DATA_DAY));
        assertThat(run.get("status").asInt()).isEqualTo(200);
        assertThat(run.at("/body/total").asInt()).isZero();
        assertThat(run.at("/body/rows").size()).isZero();
        assertThat(run.at("/body/as_of").asText()).isEqualTo(NO_DATA_DAY.toString());

        JsonNode custom = callPost("/api/screener/run",
                "{\"conditions\":[\"close > 0\"],\"limit\":30,\"as_of\":\"" + NO_DATA_DAY + "\"," +
                "\"asset_type\":\"stock\"}");
        assertThat(custom.get("status").asInt()).isEqualTo(200);
        assertThat(custom.at("/body/total").asInt()).isZero();

        JsonNode runAll = callPost("/api/screener/run_all",
                "{\"as_of\":\"" + NO_DATA_DAY + "\",\"asset_type\":\"stock\"," +
                "\"timeframe\":\"1d\",\"summary_only\":true}");
        assertThat(runAll.get("status").asInt()).isEqualTo(200);
        assertThat(runAll.at("/body/as_of").asText()).isEqualTo(NO_DATA_DAY.toString());
        assertThat(runAll.at("/body/results/consecutive_limit_ups/total").asInt()).isZero();

        JsonNode snapshot = callGet("/api/screener/market-snapshot?as_of=" + NO_DATA_DAY);
        assertThat(snapshot.get("status").asInt()).isEqualTo(200);
        assertThat(snapshot.at("/body/rows").size()).isZero();

        JsonNode ladder = callGet("/api/screener/limit-ladder?as_of=" + NO_DATA_DAY);
        assertThat(ladder.get("status").asInt()).isEqualTo(200);
        assertThat(ladder.at("/body/tiers").size()).isZero();

        // 未就绪的空转不构成缓存事实：缓存仍停在种子日
        JsonNode cached = callGet("/api/screener/cached");
        assertThat(cached.at("/body/as_of").asText()).isEqualTo(LAST.toString());
    }

    // ------------------------------------------------------------- 用户隔离

    @Test
    @Order(11)
    void cacheIsolatedPerUserAndRunsPersisted() throws Exception {
        JsonNode cached = callGet(carl, "/api/screener/cached");
        assertThat(cached.at("/body/as_of").isNull()).isTrue();
        assertThat(cached.at("/body/results").size()).isZero();
        assertThat(cached.at("/body/updated_at").isNull()).isTrue();

        JsonNode summary = callGet(carl, "/api/screener/cached-summary");
        assertThat(summary.at("/body/results").size()).isZero();
        assertThat(summary.at("/body/today_ever_counts").size()).isZero();

        JsonNode single = callGet(carl, "/api/screener/cached-result/custom");
        assertThat(single.at("/body/result").isNull()).isTrue();
        assertThat(single.at("/body/strategy_ids_by_symbol").size()).isZero();

        // bob 的运行快照按用户落库：preset ×2（run_preset + rerun）
        //   + run_all ×26（全量 25 策略 + 子集 1）+ custom ×6 = 34；carl 零行
        Long bobId = jdbc.queryForObject(
                "SELECT id FROM users WHERE username = 'scrbob'", Long.class);
        Long carlId = jdbc.queryForObject(
                "SELECT id FROM users WHERE username = 'scrcarl'", Long.class);
        Integer bobRows = jdbc.queryForObject(
                "SELECT count(*) FROM screener_runs WHERE user_id = ?", Integer.class, bobId);
        assertThat(bobRows).isEqualTo(34);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM screener_runs WHERE user_id = ? AND strategy_key = 'consecutive_limit_ups'",
                Integer.class, bobId)).isEqualTo(4);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM screener_runs WHERE user_id = ? AND strategy_key = 'custom'",
                Integer.class, bobId)).isEqualTo(6);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM screener_runs WHERE user_id = ?", Integer.class, carlId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT row_count FROM screener_runs WHERE user_id = ? AND strategy_key = 'custom' " +
                "ORDER BY created_at DESC LIMIT 1", Integer.class, bobId)).isEqualTo(3);
    }

    // ------------------------------------------------------------- 冷启动降级

    @Test
    @Order(12)
    void coldStartWhenNoEnrichedOnDisk() throws Exception {
        // 冷启动（enriched 目录整体缺席，严于单日缺分区）：全链 200 + 0 行 + as_of=null
        Path enrichedDir = dataDir.resolve("kline_daily_enriched");
        Path backup = dataDir.resolve("kline_daily_enriched.coldstart-bak");
        Files.move(enrichedDir, backup);
        try {
            JsonNode preset = callPost("/api/screener/run_preset",
                    "{\"strategy_id\":\"consecutive_limit_ups\",\"as_of\":null," +
                    "\"asset_type\":\"stock\",\"timeframe\":\"1d\"}");
            assertThat(preset.get("status").asInt()).isEqualTo(200);
            assertThat(preset.at("/body/total").asInt()).isZero();
            assertThat(preset.at("/body/as_of").isNull()).isTrue();

            JsonNode run = callPost("/api/screener/run",
                    "{\"conditions\":[\"close > 0\"],\"limit\":30,\"asset_type\":\"stock\"}");
            assertThat(run.get("status").asInt()).isEqualTo(200);
            assertThat(run.at("/body/total").asInt()).isZero();
            assertThat(run.at("/body/as_of").isNull()).isTrue();

            JsonNode snapshot = callGet("/api/screener/market-snapshot");
            assertThat(snapshot.get("status").asInt()).isEqualTo(200);
            assertThat(snapshot.at("/body/as_of").isNull()).isTrue();
            assertThat(snapshot.at("/body/rows").size()).isZero();

            JsonNode ladder = callGet("/api/screener/limit-ladder");
            assertThat(ladder.get("status").asInt()).isEqualTo(200);
            assertThat(ladder.at("/body/tiers").size()).isZero();

            // 缓存事实源在 DB，不受 parquet 缺席影响：仍停在种子日
            JsonNode cached = callGet("/api/screener/cached");
            assertThat(cached.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        } finally {
            Files.move(backup, enrichedDir);
        }
        // 还原校验：全市场快照回到 6 个在场标的
        assertThat(callGet("/api/screener/market-snapshot").at("/body/rows").size()).isEqualTo(6);
    }

    // ------------------------------------------------- 估值维度（票 M2-08）

    /**
     * 估值条件/分位/order_by/降级/鉴权（一个方法内顺序执行，前置状态自建）：
     * 空表 stale → data_not_ready + 0 行；种 600001.SH（当日 15.5 + 24 条历史递增
     * → pct=100）/000002.SZ（40.0 单观测）/000001.SZ（全 null 行）后——过滤正确
     * （未引用分位列透出 null）、分位条件命中（单观测 <20 条 fail-closed 不命中）、
     * order_by 估值列排序、null fail-closed；trade_date 整体前移 30 天 → 陈旧
     * 降级（照常用缓存过滤 + data_not_ready）；管理端点 ADMIN 放行/普通用户 403/
     * 未登录 401。fuyao base-url 已封死本地不可达端口：refreshAsync 异步线程
     * 连接拒绝被吞（仅 warn 日志），不影响断言。
     */
    @Test
    @Order(13)
    void valuationConditionsFilterAndDegrade() throws Exception {
        // 1. 空表降级：valuation_snapshots 空表 = stale → 异步刷新 + data_not_ready 标注
        JsonNode empty = callPost("/api/screener/run",
                "{\"conditions\":[\"pe_ttm > 0\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(empty.get("status").asInt()).isEqualTo(200);
        assertThat(empty.at("/body/total").asInt()).isZero();
        assertThat(empty.at("/body/data_not_ready").size()).isEqualTo(1);
        assertThat(empty.at("/body/data_not_ready/0").asText()).isEqualTo("valuation");

        // 2. 种估值数据（当日行保证 staleness 窗口内；历史行供分位观测）
        LocalDate today = LocalDate.now();
        for (int i = 1; i <= 24; i++) {
            // pe_ttm 10.0 → 14.6 逐日递增（均 < 当日 15.5）：当日值 = 25 条观测最大 → pct=100
            jdbc.update("INSERT INTO valuation_snapshots (thscode, trade_date, pe_ttm) VALUES (?,?,?)",
                    LIMIT_STREAK_3, java.sql.Date.valueOf(today.minusDays(i)), 10.0 + (24 - i) * 0.2);
        }
        jdbc.update("INSERT INTO valuation_snapshots (thscode, trade_date, pe_ttm, pb_mrq) VALUES (?,?,?,?)",
                LIMIT_STREAK_3, java.sql.Date.valueOf(today), 15.5, 2.5);
        jdbc.update("INSERT INTO valuation_snapshots (thscode, trade_date, pe_ttm) VALUES (?,?,?)",
                "000002.SZ", java.sql.Date.valueOf(today), 40.0);   // 无历史：仅 1 条观测
        jdbc.update("INSERT INTO valuation_snapshots (thscode, trade_date) VALUES (?,?)",
                LIMIT_STREAK_1, java.sql.Date.valueOf(today));   // 全列 null = 未披露行
        // 其余标的（300001.SZ/600003.SH/000005.SZ/600002.SH）不插行 → 无观测

        // 3. 过滤正确 + 门控语义：未引用的分位列在行内存在但为 null
        JsonNode filtered = callPost("/api/screener/run",
                "{\"conditions\":[\"pe_ttm < 30\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(filtered.get("status").asInt()).isEqualTo(200);
        assertThat(filtered.at("/body/total").asInt()).isEqualTo(1);
        assertThat(filtered.at("/body/rows/0/symbol").asText()).isEqualTo(LIMIT_STREAK_3);
        assertThat(filtered.at("/body/rows/0/pe_ttm").asDouble()).isEqualTo(15.5);
        assertThat(filtered.at("/body/rows/0").has("pe_ttm_pct")).isTrue();
        assertThat(filtered.at("/body/rows/0/pe_ttm_pct").isNull()).isTrue();
        assertThat(filtered.at("/body").has("data_not_ready")).isFalse();   // 新鲜：无降级标注

        // 4. 分位条件：600001 pct=100 命中；000002 单观测 <20 条 → pct null → fail-closed 不命中
        JsonNode pct = callPost("/api/screener/run",
                "{\"conditions\":[\"pe_ttm_pct >= 90\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(pct.get("status").asInt()).isEqualTo(200);
        assertThat(pct.at("/body/total").asInt()).isEqualTo(1);
        assertThat(pct.at("/body/rows/0/symbol").asText()).isEqualTo(LIMIT_STREAK_3);
        assertThat(pct.at("/body/rows/0/pe_ttm_pct").asDouble()).isEqualTo(100.0);

        // 5. order_by 估值列：desc → 000002(40.0) 首、600001(15.5) 次
        JsonNode ordered = callPost("/api/screener/run",
                "{\"conditions\":[\"pe_ttm > 0\"],\"order_by\":\"pe_ttm:desc\",\"limit\":30," +
                        "\"asset_type\":\"stock\"}");
        assertThat(ordered.get("status").asInt()).isEqualTo(200);
        assertThat(ordered.at("/body/total").asInt()).isEqualTo(2);   // 000001 全 null fail-closed 不命中
        assertThat(ordered.at("/body/rows/0/symbol").asText()).isEqualTo("000002.SZ");
        assertThat(ordered.at("/body/rows/0/pe_ttm").asDouble()).isEqualTo(40.0);
        assertThat(ordered.at("/body/rows/1/symbol").asText()).isEqualTo(LIMIT_STREAK_3);
        assertThat(ordered.at("/body/rows/1/pe_ttm").asDouble()).isEqualTo(15.5);

        // 6. 仅 order_by 引用分位列：门控分位被计算（600001 pct=100 排首，null 排尾）
        JsonNode pctOrdered = callPost("/api/screener/run",
                "{\"conditions\":[\"close > 0\"],\"order_by\":\"pe_ttm_pct:desc\",\"limit\":30," +
                        "\"asset_type\":\"stock\"}");
        assertThat(pctOrdered.get("status").asInt()).isEqualTo(200);
        assertThat(pctOrdered.at("/body/rows/0/symbol").asText()).isEqualTo(LIMIT_STREAK_3);
        assertThat(pctOrdered.at("/body/rows/0/pe_ttm_pct").asDouble()).isEqualTo(100.0);

        // 7. limit-ladder ext_columns 传估值列名：按不可投影列忽略（不 500——票08 回归防护）
        assertThat(callGet("/api/screener/limit-ladder?ext_columns=pe_ttm")
                .get("status").asInt()).isEqualTo(200);

        // 8. 陈旧降级：整表前移 30 天 → stale，但仍用现有缓存照常过滤（不阻塞主路径）
        jdbc.update("UPDATE valuation_snapshots SET trade_date = trade_date - 30");
        JsonNode stale = callPost("/api/screener/run",
                "{\"conditions\":[\"pe_ttm > 0\"],\"limit\":30,\"asset_type\":\"stock\"}");
        assertThat(stale.get("status").asInt()).isEqualTo(200);
        assertThat(stale.at("/body/total").asInt()).isEqualTo(2);
        assertThat(stale.at("/body/data_not_ready").size()).isEqualTo(1);
        assertThat(stale.at("/body/data_not_ready/0").asText()).isEqualTo("valuation");

        // data_not_ready 随快照入 JSONB → 缓存读回（custom 最新一次 = 陈旧降级运行）
        JsonNode cachedCustom = callGet("/api/screener/cached-result/custom");
        assertThat(cachedCustom.at("/body/result/data_not_ready/0").asText()).isEqualTo("valuation");

        // 9. 管理端点鉴权：未登录 401、普通用户 403、ADMIN（bob = 首注册用户）放行
        //   （fuyao 不可达 → 刷新中止，仍 200 返回汇总）
        assertThat(callPost(client(), "/api/data/valuations/refresh", "{}").get("status").asInt()).isEqualTo(401);
        assertThat(callPost(carl, "/api/data/valuations/refresh", "{}").get("status").asInt()).isEqualTo(403);
        JsonNode admin = callPost(bob, "/api/data/valuations/refresh", "{}");
        assertThat(admin.get("status").asInt()).isEqualTo(200);
        assertThat(admin.at("/body/data/not_ready").asBoolean()).isFalse();
    }
}
