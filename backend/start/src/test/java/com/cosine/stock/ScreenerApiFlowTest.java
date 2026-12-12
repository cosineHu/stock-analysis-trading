package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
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
import org.springframework.beans.factory.annotation.Qualifier;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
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
 *
 * <p>票 M3-02 追加：fuyao 指向类内 WireMock——limit-ladder [M3] 位全栈链路
 * （SYSTEM 池 key → 官方池/炸板池命中 → status 与 sealed 族/counts_raw/source）、
 * 3002 未就绪降级（本地回退如实标注）、无 stub（404）回退 + 密钥边界（响应无
 * 明文密钥）；官方路径用例把 stub 注册收在 try/finally 内，不影响既有用例语义。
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
        // 票 M3-02：fuyao 指向类内 WireMock 假上游——无匹配 stub 的请求一律 404
        //（callerError 快速失败）→ 官方口径缺席 → 本地回退，既有用例语义不变；
        // 官方路径/3002 降级路径由尾部队列用例显式 stub。TTL 压到 1s 供用例隔离。
        registry.add("app.data.fuyao.base-url", () -> fuyao.baseUrl());
        registry.add("app.screener.ladder.official-cache-ttl-sec", () -> "1");
    }

    /** 假 fuyao（票 M3-02）：limit-ladder 官方口径链路的全栈回放。 */
    static final WireMockServer fuyao = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        fuyao.start();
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

    /** ETF enriched 分表（checkpoint §三十五；求值资产面路由的 etf 侧）。 */
    @Autowired
    @Qualifier("parquetEtfEnrichedRepository")
    ParquetEnrichedRepository etfEnrichedRepository;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    SecretCrypto crypto;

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
        // 票 M3-02：SYSTEM 链供 key（env FUYAO_API_KEY → sys_data_source_pool）——
        // 池内种加密 fuyao key，官方口径取数链（解密→X-api-key）全栈生效
        var enc = crypto.encrypt("fk-s1-pool-key");
        jdbc.update("INSERT INTO sys_data_source_pool (provider, label, ciphertext, iv, "
                        + "auth_tag, key_version, enabled) VALUES ('fuyao','s1-test',?,?,?,?,true)",
                enc.ciphertext(), enc.iv(), enc.authTag(), enc.keyVersion());
        bob = Api.loginClient(port, "scrbob");
        carl = Api.loginClient(port, "scrcarl");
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

    /** HTTP 面收拢 testsupport.Api（票 M6-01）；bob 绑定糖衣保留本域可读性。 */
    JsonNode callGet(HttpClient client, String path) throws Exception {
        return Api.call(port, client, "GET", path);
    }

    JsonNode callPost(HttpClient client, String path, String jsonBody) throws Exception {
        return Api.call(port, client, "POST", path, jsonBody);
    }

    JsonNode callPost(String path, String jsonBody) throws Exception {
        return callPost(bob, path, jsonBody);
    }

    JsonNode callGet(String path) throws Exception {
        return callGet(bob, path);
    }

    /** detail params schema 里某参数的 default 值（覆盖 merge 后的有效默认）。 */
    private static int paramDefault(JsonNode detail, String paramId) {
        for (JsonNode p : detail.at("/body/params")) {
            if (paramId.equals(p.path("id").asText())) {
                return p.path("default").asInt();
            }
        }
        throw new AssertionError("param not in schema: " + paramId);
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
        assertThat(callGet(Api.newClient(), "/api/screener/strategies").get("status").asInt()).isEqualTo(401);
        assertThat(callGet(Api.newClient(), "/api/screener/cached").get("status").asInt()).isEqualTo(401);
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
        // META 评分接线（checkpoint §二十九）：单候选截面不变化 → 每字段 0.5 →
        // score = 100 × 0.5（scoring {连板:0.5, 涨幅:0.3, 成交额:0.2} 权重归一无关）
        assertThat(row.has("score")).isTrue();
        assertThat(row.get("score").asDouble()).isCloseTo(50.0, within(1e-6));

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

        // 未知 asset_type fail-closed（SCREENER-007 唯一门：stock|etf 之外不收，
        // index 面无策略目录；etf 已翻面为可运行资产面——checkpoint §三十五）
        JsonNode etf = callPost("/api/screener/run_preset",
                "{\"strategy_id\":\"consecutive_limit_ups\",\"asset_type\":\"index\",\"timeframe\":\"1d\"}");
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

    /**
     * M154 对齐上游 /api/screener/trading-dates：策略可选交易日 = enriched
     * 分区日期升序（种子恰好 DAYS 全 36 日），holiday_dates 上游取自
     * tivelo_market_cn 规则包（本部署未接入）→ 如实空列表。
     */
    @Test
    @Order(75)
    void tradingDatesListsSeededPartitionsAscending() throws Exception {
        JsonNode resp = callGet("/api/screener/trading-dates");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode dates = resp.at("/body/available_dates");
        assertThat(dates.isArray()).isTrue();
        assertThat(dates.size()).isEqualTo(DAYS.size());
        assertThat(dates.get(0).asText()).isEqualTo(DAYS.get(0).toString());
        assertThat(dates.get(dates.size() - 1).asText()).isEqualTo(LAST.toString());
        for (int i = 1; i < dates.size(); i++) {
            assertThat(dates.get(i).asText()).isGreaterThan(dates.get(i - 1).asText());
        }
        assertThat(resp.at("/body/holiday_dates").isArray()).isTrue();
        assertThat(resp.at("/body/holiday_dates").size()).isZero();
        // etf 面（无种子分区）→ 空数组；非法 asset_type → SCREENER-007 400
        JsonNode etf = callGet("/api/screener/trading-dates?asset_type=etf");
        assertThat(etf.at("/body/available_dates").size()).isZero();
        JsonNode bad = callGet("/api/screener/trading-dates?asset_type=index");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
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

    /**
     * [M25-P1] promotion 契约：连板晋级率块 + promoted/broken 成员明细。
     * 种子语义——600001 在 DAYS[33]/[34]/[35]（0 基）分别 1/2/3 板，000001 仅末日
     * 首板。故 LAST 日：昨日 2 板×1 → 今日 3 板×1（rate=1.0，晋级名单=600001）；
     * 昨日首板层 0 只（rate=null，分母缺不冒充 0%）。DAY34 日前一日全无连板 →
     * 无基准，promotion 空数组（不造 100%）。
     */
    @Test
    @Order(81)
    void limitLadderPromotionRowsContract() throws Exception {
        JsonNode resp = callGet("/api/screener/limit-ladder");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode promo = resp.at("/body/promotion");
        assertThat(promo.isArray()).isTrue();
        // maxFrom = max(昨日最高 2, 今日最高 3 - 1) = 2 → 两层
        assertThat(promo.size()).isEqualTo(2);
        // 每行四计数键 + 两名单键俱在（前端零判断）
        for (JsonNode row : promo) {
            assertThat(row.has("from")).isTrue();
            assertThat(row.has("yesterday")).isTrue();
            assertThat(row.has("today")).isTrue();
            assertThat(row.has("rate")).isTrue();
            assertThat(row.has("promoted")).isTrue();
            assertThat(row.has("broken")).isTrue();
        }

        // from=1：昨日首板 0 只 → yesterday=0、rate=null（分母缺不冒充 0%）
        assertThat(promo.get(0).get("from").asInt()).isEqualTo(1);
        assertThat(promo.get(0).get("yesterday").asInt()).isZero();
        assertThat(promo.get(0).get("today").asInt()).isZero();
        assertThat(promo.get(0).get("rate").isNull()).isTrue();
        assertThat(promo.get(0).get("promoted").size()).isZero();
        assertThat(promo.get(0).get("broken").size()).isZero();

        // from=2：昨 1 → 今 1，rate=1.0，晋级名单即 600001；无断板
        JsonNode second = promo.get(1);
        assertThat(second.get("from").asInt()).isEqualTo(2);
        assertThat(second.get("yesterday").asInt()).isEqualTo(1);
        assertThat(second.get("today").asInt()).isEqualTo(1);
        assertThat(second.get("rate").asDouble()).isEqualTo(1.0);
        assertThat(second.at("/promoted/0/symbol").asText()).isEqualTo(LIMIT_STREAK_3);
        assertThat(second.at("/promoted/0").has("name")).isTrue();
        assertThat(second.get("broken").size()).isZero();

        // 历史日无昨日基准（前一日无任何连板）→ 空数组，不造数
        JsonNode day34 = callGet("/api/screener/limit-ladder?as_of=" + DAY34);
        assertThat(day34.at("/body/promotion").isArray()).isTrue();
        assertThat(day34.at("/body/promotion").size()).isZero();

        // direction=down（跌停梯队）同样透出 promotion 块（本地口径与方向无关）
        JsonNode down = callGet("/api/screener/limit-ladder?direction=down");
        assertThat(down.at("/body/promotion").isArray()).isTrue();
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
     * 未登录 401。fuyao 指向 WireMock 且无估值 stub：refreshAsync 异步线程 404
     * 快速失败被吞（仅 warn 日志），不影响断言。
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
                    LIMIT_STREAK_3, Date.valueOf(today.minusDays(i)), 10.0 + (24 - i) * 0.2);
        }
        jdbc.update("INSERT INTO valuation_snapshots (thscode, trade_date, pe_ttm, pb_mrq) VALUES (?,?,?,?)",
                LIMIT_STREAK_3, Date.valueOf(today), 15.5, 2.5);
        jdbc.update("INSERT INTO valuation_snapshots (thscode, trade_date, pe_ttm) VALUES (?,?,?)",
                "000002.SZ", Date.valueOf(today), 40.0);   // 无历史：仅 1 条观测
        jdbc.update("INSERT INTO valuation_snapshots (thscode, trade_date) VALUES (?,?)",
                LIMIT_STREAK_1, Date.valueOf(today));   // 全列 null = 未披露行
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
        assertThat(callPost(Api.newClient(), "/api/data/valuations/refresh", "{}").get("status").asInt()).isEqualTo(401);
        assertThat(callPost(carl, "/api/data/valuations/refresh", "{}").get("status").asInt()).isEqualTo(403);
        JsonNode admin = callPost(bob, "/api/data/valuations/refresh", "{}");
        assertThat(admin.get("status").asInt()).isEqualTo(200);
        assertThat(admin.at("/body/data/not_ready").asBoolean()).isFalse();
    }

    // --------------------------------------------- ETF 求值面（checkpoint §三十五）

    static final String ETF_SYMBOL = "510300.SH";

    /** etf 面直写种子：单标的 36 交易日（window 需求与股票面同规格），晚于
     * Order(13) 落盘——不影响前序股票面断言的候选集。 */
    void seedEtfFace() {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= DAYS.size(); i++) {
            LocalDate date = DAYS.get(i - 1);
            double close = 4.0 + i * 0.01;
            KlineRow raw = new KlineRow(ETF_SYMBOL, date, close * 0.995, close * 1.01,
                    close * 0.99, close, 1_000_000.0, 6e8 + i * 1e5);
            rows.add(EnrichedRow.builder(raw, raw).build());
        }
        etfEnrichedRepository.upsert(rows);
    }

    /**
     * etf 资产面（kline_etf_enriched 独立分表）：目录按 META asset_types 裁剪
     * （13 只 etf-capable，stock-only/组合不入）；/run 与 /run_preset 路由 etf
     * 分表（股票标的不可见——面隔离）；stock-only 策略在 etf 面自然 0 行
     * （连板列恒 0，上游 instruments=None 同语义）；run_all 默认集按面裁剪。
     */
    @Test
    @Order(14)
    void etfEvaluationFaceIsolationAndFiltering() throws Exception {
        seedEtfFace();

        // 目录：asset_type=etf → 恰 13 条、全部声明 etf；stock-only 与组合缺席；
        // 缺省（无参）目录仍是 25 条 builtin（组合库此时尚空）。
        JsonNode etfCatalog = callGet("/api/screener/strategies?asset_type=etf");
        assertThat(etfCatalog.get("status").asInt()).isEqualTo(200);
        JsonNode etfPresets = etfCatalog.at("/body/presets");
        assertThat(etfPresets.size()).isEqualTo(13);
        for (JsonNode p : etfPresets) {
            JsonNode types = p.get("asset_types");
            assertThat(types.toString()).contains("etf");
            assertThat(p.has("children")).isFalse();   // 组合不入 etf 目录
        }
        assertThat(preset(etfCatalog, "boll_breakout")).isNotNull();
        assertThat(preset(etfCatalog, "consecutive_limit_ups")).isNull();
        assertThat(preset(etfCatalog, "factor_rank_research")).isNull();
        assertThat(callGet("/api/screener/strategies").at("/body/presets").size()).isEqualTo(25);

        // /run etf：条件求值路由 etf 分表——close > 3 只命中 510300.SH（股票面
        // 同条件 6 行的候选集完全隔离）；行数值取自 etf 面。
        JsonNode etfRun = callPost("/api/screener/run",
                "{\"conditions\":[\"close > 3\"],\"limit\":30,\"asset_type\":\"etf\"}");
        assertThat(etfRun.get("status").asInt()).isEqualTo(200);
        assertThat(etfRun.at("/body/total").asInt()).isEqualTo(1);
        assertThat(etfRun.at("/body/rows/0/symbol").asText()).isEqualTo(ETF_SYMBOL);
        assertThat(etfRun.at("/body/rows/0/close").asDouble()).isEqualTo(4.36);
        // 面隔离反证：stock 面 close > 0 无 ETF 标的
        JsonNode stockRun = callPost("/api/screener/run",
                "{\"conditions\":[\"close > 0\"],\"limit\":30,\"asset_type\":\"stock\"}");
        List<String> stockSymbols = new ArrayList<>();
        stockRun.at("/body/rows").forEach(r -> stockSymbols.add(r.get("symbol").asText()));
        assertThat(stockSymbols).doesNotContain(ETF_SYMBOL);

        // stock-only 策略在 etf 面：连板列恒 0（ETF 无 A股涨停面）→ 自然 0 行
        JsonNode streakOnEtf = callPost("/api/screener/run_preset",
                "{\"strategy_id\":\"consecutive_limit_ups\",\"asset_type\":\"etf\",\"timeframe\":\"1d\"}");
        assertThat(streakOnEtf.get("status").asInt()).isEqualTo(200);
        assertThat(streakOnEtf.at("/body/total").asInt()).isZero();
        assertThat(streakOnEtf.at("/body/strategy").asText()).isEqualTo("consecutive_limit_ups");

        // etf-capable 策略在 etf 面：ma_golden_cross（可跨面）对 etf 序列评估
        // → 200 且形状齐备（行数随参数语义，不造数断言）
        JsonNode crossOnEtf = callPost("/api/screener/run_preset",
                "{\"strategy_id\":\"ma_golden_cross\",\"asset_type\":\"etf\",\"timeframe\":\"1d\"}");
        assertThat(crossOnEtf.get("status").asInt()).isEqualTo(200);
        assertThat(crossOnEtf.at("/body/strategy").asText()).isEqualTo("ma_golden_cross");
        assertThat(crossOnEtf.at("/body/total").asInt()).isGreaterThanOrEqualTo(0);

        // run_all etf 默认集：结果键 ⊆ 13 只 etf-capable（stock-only 不入批）
        JsonNode etfAll = callPost("/api/screener/run_all",
                "{\"as_of\":null,\"asset_type\":\"etf\",\"timeframe\":\"1d\",\"summary_only\":true}");
        assertThat(etfAll.get("status").asInt()).isEqualTo(200);
        assertThat(etfAll.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        JsonNode results = etfAll.at("/body/results");
        assertThat(results.size()).isEqualTo(13);
        List<String> expected = List.of("boll_breakout", "breakout_new_high_60d",
                "low_volatility_leader", "bullish_alignment", "rsi_midline_pullback",
                "ma_convergence_breakout", "ma_golden_cross", "macd_golden",
                "pullback_to_support", "n_day_low_reversal", "trend_breakout",
                "volume_price_surge", "oversold_bounce");
        List<String> keys = new ArrayList<>();
        results.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyInAnyOrderElementsOf(expected);
    }

    // ------------------------------------------------- 涨停官方口径（票 M3-02）

    /** S2 fixture（start 模块 src/test/resources/fuyao/，与 infrastructure 同风格）。 */
    static String fixture(String name) throws Exception {
        return Files.readString(Path.of("src/test/resources/fuyao").resolve(name));
    }

    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final String POOL_PATH = "/api/a-share/special-data/limit-up-pool";
    static final String BREAK_PATH = "/api/a-share/special-data/limit-break-pool";

    /**
     * 官方口径全栈链路（WireMock 回放 docs/api 契约）：SYSTEM 链池 key 解密 →
     * X-api-key → 涨停池/炸板池命中 → tiers 按 continue_day_cnt 官方分层、
     * sealed_status=real/fake、sealed_vol=封单额；counts.up=官方池规模（counts_raw
     * 保持本地口径基线），source 如实标注 official/local。as_of=DAY30（本用例
     * 专用键，避免命中前序用例的 TTL 负缓存）。
     */
    @Test
    @Order(20)
    void officialLadderOverFuyaoPools() throws Exception {
        long dateMs = DAY30.atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
        try {
            fuyao.stubFor(get(urlPathEqualTo(POOL_PATH))
                    .withQueryParam("date_ms", equalTo(String.valueOf(dateMs)))
                    .withQueryParam("page", equalTo("1"))
                    .withQueryParam("size", equalTo("200"))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody(fixture("limit-up-pool-ok.json"))));
            fuyao.stubFor(get(urlPathEqualTo(BREAK_PATH))
                    .withQueryParam("date_ms", equalTo(String.valueOf(dateMs)))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody(fixture("limit-break-pool-ok.json"))));

            JsonNode resp = callGet("/api/screener/limit-ladder?as_of=" + DAY30);
            assertThat(resp.get("status").asInt()).isEqualTo(200);
            assertThat(resp.at("/body/as_of").asText()).isEqualTo(DAY30.toString());
            assertThat(resp.at("/body/source/up").asText()).isEqualTo("official");
            assertThat(resp.at("/body/source/down").asText()).isEqualTo("local");
            assertThat(resp.at("/body/sealed_ready").asBoolean()).isTrue();
            // 历史日期不给出就绪龄（TSP depth_service 同语义：非当日 → null）
            assertThat(resp.at("/body/sealed_age").isNull()).isTrue();

            // 3 板层：官方字段全量（官方 name/close、sealed real + 封单额）
            JsonNode streak = resp.at("/body/tiers/0/stocks/0");
            assertThat(resp.at("/body/tiers/0/boards").asInt()).isEqualTo(3);
            assertThat(streak.get("symbol").asText()).isEqualTo(LIMIT_STREAK_3);
            assertThat(streak.get("name").asText()).isEqualTo("STREAK3-OFFICIAL");
            assertThat(streak.get("close").asDouble()).isEqualTo(13.31);
            assertThat(streak.get("status").asText()).isEqualTo("limit_up");
            assertThat(streak.get("sealed_status").asText()).isEqualTo("real");
            assertThat(streak.get("sealed_vol").asDouble()).isEqualTo(5.2e7);
            assertThat(streak.get("consecutive_limit_ups").asInt()).isEqualTo(3);
            assertThat(streak.get("is_one_word").asBoolean()).isFalse();   // 本地 bar OHLC 非一字

            // 1 板层：real 首板 + 炸板（fake）同层；主状态在前
            assertThat(resp.at("/body/tiers/1/boards").asInt()).isEqualTo(1);
            assertThat(resp.at("/body/tiers/1/stocks/0/symbol").asText()).isEqualTo(LIMIT_STREAK_1);
            assertThat(resp.at("/body/tiers/1/stocks/0/sealed_status").asText()).isEqualTo("real");
            assertThat(resp.at("/body/tiers/1/stocks/0/sealed_vol").asDouble()).isEqualTo(8800000.5);
            assertThat(resp.at("/body/tiers/1/stocks/1/symbol").asText()).isEqualTo("600003.SH");
            assertThat(resp.at("/body/tiers/1/stocks/1/status").asText()).isEqualTo("broken");
            assertThat(resp.at("/body/tiers/1/stocks/1/sealed_status").asText()).isEqualTo("fake");
            assertThat(resp.at("/body/tiers/1/stocks/1/sealed_vol").isNull()).isTrue();

            // counts.up = 官方池规模；counts_raw 保持本地连板口径基线（DAY30 本地无连板）
            assertThat(resp.at("/body/counts/up").asInt()).isEqualTo(2);
            assertThat(resp.at("/body/counts/down").asInt()).isEqualTo(0);
            assertThat(resp.at("/body/counts_raw/up").asInt()).isEqualTo(0);
            assertThat(resp.at("/body/counts_raw/down").asInt()).isEqualTo(0);
            assertThat(resp.at("/body/sealed_counts/real").asInt()).isEqualTo(2);
            assertThat(resp.at("/body/sealed_counts/fake").asInt()).isEqualTo(1);
            assertThat(resp.at("/body/sealed_counts/pending").asInt()).isEqualTo(0);
            assertThat(resp.at("/body/sealed_counts_up/real").asInt()).isEqualTo(2);
            assertThat(resp.at("/body/sealed_counts_up/fake").asInt()).isEqualTo(1);
            assertThat(resp.at("/body/sealed_counts_down/real").asInt()).isEqualTo(0);

            // SYSTEM 链：池内密钥解密后进 X-api-key（明文不落响应）
            var poolRequests = fuyao.findAll(
                    WireMock.getRequestedFor(
                            urlPathEqualTo(POOL_PATH)));
            assertThat(poolRequests).isNotEmpty();
            assertThat(poolRequests.get(0).getHeader("X-api-key")).isNotBlank();
        } finally {
            fuyao.resetAll();
        }
    }

    /**
     * 3002 降级路径（数据未就绪禁止补零）：池 3002 → 官方缺席 → 本地连板推导，
     * source=local、sealed_ready=false、sealed_age=null、sealed 族零形；既有
     * tiers/counts 形状零回归（票07 断言语义）。
     */
    @Test
    @Order(21)
    void ladderDegradesToLocalWhenPoolsNotReady() throws Exception {
        try {
            String notReady = """
                    {"code":3002,"message":"data not ready yet","request_id":"req-3002","data":null}
                    """;
            fuyao.stubFor(get(urlPathEqualTo(POOL_PATH))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody(notReady)));
            fuyao.stubFor(get(urlPathEqualTo(BREAK_PATH))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody(notReady)));

            JsonNode resp = callGet("/api/screener/limit-ladder?as_of=" + DAY34);
            assertThat(resp.get("status").asInt()).isEqualTo(200);
            assertThat(resp.at("/body/source/up").asText()).isEqualTo("local");
            assertThat(resp.at("/body/source/down").asText()).isEqualTo("local");
            assertThat(resp.at("/body/sealed_ready").asBoolean()).isFalse();
            assertThat(resp.at("/body/sealed_age").isNull()).isTrue();

            // 票07 本地形状零回归：第 34 交易日 600001 首板单层
            assertThat(resp.at("/body/tiers").size()).isEqualTo(1);
            assertThat(resp.at("/body/tiers/0/boards").asInt()).isEqualTo(1);
            assertThat(resp.at("/body/tiers/0/stocks/0/symbol").asText()).isEqualTo(LIMIT_STREAK_3);
            assertThat(resp.at("/body/tiers/0/stocks/0/status").asText()).isEqualTo("limit_up");
            // 官方缺失 → sealed_* 缺省 null（不冒充官方），is_one_word 仍由本地 bar OHLC 判定
            assertThat(resp.at("/body/tiers/0/stocks/0/sealed_status").isNull()).isTrue();
            assertThat(resp.at("/body/tiers/0/stocks/0/sealed_vol").isNull()).isTrue();
            assertThat(resp.at("/body/tiers/0/stocks/0/is_one_word").asBoolean()).isFalse();
            assertThat(resp.at("/body/counts/up").asInt()).isEqualTo(1);
            assertThat(resp.at("/body/counts_raw/up").asInt()).isEqualTo(1);

            // sealed 族降级零形（不是 null、不是编造）
            assertThat(resp.at("/body/sealed_counts/real").asInt()).isZero();
            assertThat(resp.at("/body/sealed_counts_up/fake").asInt()).isZero();
            assertThat(resp.at("/body/sealed_counts_down/pending").asInt()).isZero();
        } finally {
            fuyao.resetAll();
        }
    }

    /**
     * 官方缺失回退（404/网络级失败）+ 密钥边界回归：无 stub → 上游 404 → 本地
     * 口径照常；X-api-key 携带 SYSTEM 链密钥，响应体不含任何明文密钥。
     * as_of=首交易日（全类未用过的缓存键 → 必然真实触达上游）。
     */
    @Test
    @Order(22)
    void ladderFallsBackWhenUpstreamMissingWithoutSecretLeak() throws Exception {
        LocalDate day1 = DAYS.get(0);
        JsonNode resp = callGet("/api/screener/limit-ladder?as_of=" + day1);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/as_of").asText()).isEqualTo(day1.toString());
        assertThat(resp.at("/body/source/up").asText()).isEqualTo("local");
        assertThat(resp.at("/body/source/down").asText()).isEqualTo("local");
        assertThat(resp.at("/body/sealed_ready").asBoolean()).isFalse();
        assertThat(resp.at("/body/sealed_age").isNull()).isTrue();
        assertThat(resp.at("/body/tiers").size()).isZero();     // 首日无连板 → 空 tiers
        assertThat(resp.at("/body/counts/up").asInt()).isZero();
        assertThat(resp.at("/body/counts_raw/up").asInt()).isZero();
        assertThat(resp.at("/body/sealed_counts/real").asInt()).isZero();

        // 密钥边界：取数请求带 X-api-key（SYSTEM 链），响应体无明文密钥（§9.4）
        var poolRequests = fuyao.findAll(
                WireMock.getRequestedFor(
                        urlPathEqualTo(POOL_PATH)));
        assertThat(poolRequests).isNotEmpty();
        assertThat(poolRequests.get(poolRequests.size() - 1).getHeader("X-api-key")).isNotBlank();
        assertThat(resp.toString()).doesNotContain("fk-s1-pool-key");
    }

    /**
     * [M126] 断板行以「当日本地分区在位」为前提 + 顶层 prev_as_of 透出。
     *
     * <p>修的真缺陷：官方池「成功但为空」时（节假日/未来日无池数据是合法答案），
     * 旧实现仍拿**前一分区**的连板名单推 failed，等于给一个根本不存在的交易日
     * 编出「昨日 N 板今日全断」——实测 2026-11-22（周日，无分区）返回三层 30 只
     * 全 failed、close 全 null、counts.up=0。上游 {@code screener.py} 对空 df 直接
     * 返回空 tiers，本块取同义。断言口径：**空池不产生任何 failed 行**，且
     * prev_as_of 如实给前一分区（对比面仍可计算），首日则 null。
     */
    @Test
    @Order(23)
    void ladderDoesNotFabricateFailedRowsOnDayWithoutPartition() throws Exception {
        // 种子区间内（2026-06 起的 36 个工作日）的周六：既无 enriched 分区，
        // 前一分区又在位（prevConsec 非空——正是编数的温床）
        LocalDate saturday = LocalDate.of(2026, 6, 13);
        assertThat(saturday.getDayOfWeek()).isEqualTo(DayOfWeek.SATURDAY);
        String emptyPool = """
                {"code":0,"message":"ok","request_id":"req-empty","data":{
                  "timestamp":1783612800000,
                  "pagination":{"total":0,"pages":0,"size":200,"page":1},
                  "item":[]}}
                """;
        try {
            fuyao.stubFor(get(urlPathEqualTo(POOL_PATH))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody(emptyPool)));
            fuyao.stubFor(get(urlPathEqualTo(BREAK_PATH))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody(emptyPool)));

            JsonNode resp = callGet("/api/screener/limit-ladder?as_of=" + saturday);
            assertThat(resp.get("status").asInt()).isEqualTo(200);
            assertThat(resp.at("/body/as_of").asText()).isEqualTo(saturday.toString());
            // 官方口径成立（空池是合法答案）——source 仍如实标 official
            assertThat(resp.at("/body/source/up").asText()).isEqualTo("official");
            // 关键断言：零 failed 行（旧实现此处给出 30 只全断板）
            JsonNode tiers = resp.at("/body/tiers");
            for (JsonNode tier : tiers) {
                for (JsonNode stock : tier.get("stocks")) {
                    assertThat(stock.get("status").asText()).isNotEqualTo("failed");
                }
            }
            assertThat(resp.at("/body/tiers").size()).isZero();
            assertThat(resp.at("/body/counts/up").asInt()).isZero();
            assertThat(resp.at("/body/counts_raw/up").asInt()).isZero();
            // 断板不出行，但「昨日面」仍如实透出（前端两面对比用）
            assertThat(resp.at("/body/prev_as_of").asText()).isEqualTo("2026-06-12");
        } finally {
            fuyao.resetAll();
        }
    }

    /** [M126] prev_as_of 契约：历史日 → 前一分区；首日 → null（无更早分区）。 */
    @Test
    @Order(24)
    void ladderExposesPrevPartitionDate() throws Exception {
        JsonNode last = callGet("/api/screener/limit-ladder?as_of=" + LAST);
        assertThat(last.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        assertThat(last.at("/body/prev_as_of").asText()).isEqualTo(DAYS.get(DAYS.size() - 2).toString());

        JsonNode first = callGet("/api/screener/limit-ladder?as_of=" + DAYS.get(0));
        assertThat(first.at("/body/as_of").asText()).isEqualTo(DAYS.get(0).toString());
        assertThat(first.at("/body/prev_as_of").isNull()).isTrue();
    }

    @Test
    @Order(30)
    void runAllIncludesCompositeBatch() throws Exception {
        // run_all 批量含组合（checkpoint §二十五，撤 §十二「run_all 批量不含
        // 组合」边界）：直写组合档 → 显式子集含组合 id（组合库先行解析）→
        // 全量 run_all 含组合 → 清档还原（不影响快照计数类用例重跑）。
        Path comboRoot = dataDir.resolve("user_data").resolve("strategies")
                .resolve("composite");
        Files.createDirectories(comboRoot);
        String comboId = "combo_batch_all";
        String doc = "{\"schema_version\":1,\"id\":\"" + comboId + "\","
                + "\"name\":\"批量组合\",\"description\":\"\","
                + "\"children\":[{\"strategy_id\":\"consecutive_limit_ups\",\"weight\":1.0},"
                + "{\"strategy_id\":\"strong_open\",\"weight\":1.0}],"
                + "\"source\":\"composite\"}";
        Files.writeString(comboRoot.resolve(comboId + ".json"), doc, StandardCharsets.UTF_8);
        try {
            // 显式子集：组合 id 组合库先行解析（不落 builtin unknown 400）
            JsonNode subset = callPost("/api/screener/run_all", """
                    {"as_of":"%s","strategy_ids":["%s"],"asset_type":"stock",
                     "timeframe":"1d","summary_only":false}
                    """.formatted(LAST, comboId));
            assertThat(subset.get("status").asInt()).isEqualTo(200);
            JsonNode comboResult = subset.at("/body/results/" + comboId);
            assertThat(comboResult.isMissingNode()).isFalse();
            assertThat(comboResult.at("/total").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(comboResult.at("/as_of").asText()).isEqualTo(LAST.toString());
            // 全量：builtin 25 + 组合 1 = 26（上游 engine.list_strategies 全量含 composite）
            JsonNode full = callPost("/api/screener/run_all", """
                    {"as_of":"%s","strategy_ids":null,"asset_type":"stock",
                     "timeframe":"1d","summary_only":true}
                    """.formatted(LAST));
            assertThat(full.at("/body/results").size()).isEqualTo(26);
            assertThat(full.at("/body/results/" + comboId).isMissingNode()).isFalse();
        } finally {
            Files.deleteIfExists(comboRoot.resolve(comboId + ".json"));
        }
        // 清档后还原 25（组合按文件即时生效，无缓存层）
        JsonNode restored = callPost("/api/screener/run_all", """
                {"as_of":"%s","strategy_ids":null,"asset_type":"stock",
                 "timeframe":"1d","summary_only":true}
                """.formatted(LAST));
        assertThat(restored.at("/body/results").size()).isEqualTo(25);
    }

    @Test
    @Order(31)
    void strategyConfigPersistsAndDrivesRun() throws Exception {
        // 策略参数覆盖全链（checkpoint §二十七，撤 M2 A5 shim）：保存 → detail
        // 回读（name/params_defaults merge）→ run_preset 覆盖参数生效
        // （min_boards 2→4：连板第 3 板不再命中 total 1→0）→ PATCH 不丢键 →
        // DELETE 重置回默认。
        String sid = "consecutive_limit_ups";
        var save = callPost("/api/strategies/config", """
                {"strategy_id":"%s","overrides":{"name":"改名连板","display_limit":7,
                 "params":{"min_boards":4}}}
                """.formatted(sid));
        assertThat(save.get("status").asInt()).isEqualTo(200);
        assertThat(save.at("/body/ok").asBoolean()).isTrue();
        // detail 回读：名称覆盖 + params default 并覆盖值 + display_limit
        JsonNode detail = callGet("/api/strategies/" + sid);
        assertThat(detail.at("/body/name").asText()).isEqualTo("改名连板");
        assertThat(detail.at("/body/display_limit").asInt()).isEqualTo(7);
        assertThat(paramDefault(detail, "min_boards")).isEqualTo(4);
        // 运行链生效：覆盖 min_boards=4 → 夹具连板第 3 板不再命中
        JsonNode run = callPost("/api/screener/run_preset", """
                {"strategy_id":"%s","as_of":"%s","asset_type":"stock","timeframe":"1d"}
                """.formatted(sid, LAST));
        assertThat(run.get("status").asInt()).isEqualTo(200);
        assertThat(run.at("/body/total").asInt()).isZero();
        // PATCH 增量：只动 display_limit 不丢 params/name
        var patch = Api.call(port, bob, "PATCH", "/api/strategies/config", """
                {"strategy_id":"%s","overrides":{"display_limit":9}}
                """.formatted(sid));
        assertThat(patch.get("status").asInt()).isEqualTo(200);
        JsonNode afterPatch = callGet("/api/strategies/" + sid);
        assertThat(afterPatch.at("/body/name").asText()).isEqualTo("改名连板");
        assertThat(afterPatch.at("/body/display_limit").asInt()).isEqualTo(9);
        assertThat(paramDefault(afterPatch, "min_boards")).isEqualTo(4);
        // 重置：回默认（name=连板股、min_boards=2 → run_preset 复原 total=1）
        var reset = Api.call(port, bob, "DELETE", "/api/strategies/config/" + sid, null);
        assertThat(reset.get("status").asInt()).isEqualTo(200);
        JsonNode afterReset = callGet("/api/strategies/" + sid);
        assertThat(afterReset.at("/body/name").asText()).isEqualTo("连板股");
        // 重置回目录默认（checkpoint §二十八 META 接线：display_limit 目录真值 100）
        assertThat(afterReset.at("/body/display_limit").asInt()).isEqualTo(100);
        assertThat(paramDefault(afterReset, "min_boards")).isEqualTo(2);
        JsonNode rerun = callPost("/api/screener/run_preset", """
                {"strategy_id":"%s","as_of":"%s","asset_type":"stock","timeframe":"1d"}
                """.formatted(sid, LAST));
        assertThat(rerun.at("/body/total").asInt()).isEqualTo(1);
    }

    @Test
    @Order(32)
    void overlayFilterDrivesRunChainAndSaveGate() throws Exception {
        // M138：overlay_filter 覆盖 → 运行链真语义（Stage 2.5 入场硬过滤）+
        // 保存门（上游 validate_overlay_conditions 移植）。夹具与 Order(31) 同：
        // consecutive_limit_ups 默认 total=1。
        String sid = "consecutive_limit_ups";
        // ① 未配置 = 未覆盖：空列表保存 200，运行与基线同形（字节级零行为变化）
        var saveEmpty = callPost("/api/strategies/config", """
                {"strategy_id":"%s","overrides":{"overlay_filter":[]}}
                """.formatted(sid));
        assertThat(saveEmpty.get("status").asInt()).isEqualTo(200);
        JsonNode runEmpty = callPost("/api/screener/run_preset", """
                {"strategy_id":"%s","as_of":"%s","asset_type":"stock","timeframe":"1d"}
                """.formatted(sid, LAST));
        assertThat(runEmpty.at("/body/total").asInt()).isEqualTo(1);
        // ② 恒真条件 → 门放行 → total 不变（1）
        var savePass = callPost("/api/strategies/config", """
                {"strategy_id":"%s","overrides":{"overlay_filter":[
                    {"left":"close","op":">","right":"0.01"}]}}
                """.formatted(sid));
        assertThat(savePass.get("status").asInt()).isEqualTo(200);
        JsonNode runPass = callPost("/api/screener/run_preset", """
                {"strategy_id":"%s","as_of":"%s","asset_type":"stock","timeframe":"1d"}
                """.formatted(sid, LAST));
        assertThat(runPass.at("/body/total").asInt()).isEqualTo(1);
        // ③ 恒假条件 → 门杀死唯一命中 → total 1→0（Stage 2.5 生效证明）
        var saveVeto = callPost("/api/strategies/config", """
                {"strategy_id":"%s","overrides":{"overlay_filter":[
                    {"left":"close","op":">","right":"999999"}]}}
                """.formatted(sid));
        assertThat(saveVeto.get("status").asInt()).isEqualTo(200);
        JsonNode runVeto = callPost("/api/screener/run_preset", """
                {"strategy_id":"%s","as_of":"%s","asset_type":"stock","timeframe":"1d"}
                """.formatted(sid, LAST));
        assertThat(runVeto.at("/body/total").asInt()).isZero();
        // ④ 保存门：字段不在白名单 → 400 STRATEGY-005（非法配置不落盘）
        var saveBad = callPost("/api/strategies/config", """
                {"strategy_id":"%s","overrides":{"overlay_filter":[
                    {"left":"pe","op":">","right":"10"}]}}
                """.formatted(sid));
        assertThat(saveBad.get("status").asInt()).isEqualTo(400);
        assertThat(saveBad.at("/body/errCode").asText()).isEqualTo("STRATEGY-005");
        // ⑤ 重置：回默认态，运行复原 total=1
        var reset = Api.call(port, bob, "DELETE", "/api/strategies/config/" + sid, null);
        assertThat(reset.get("status").asInt()).isEqualTo(200);
        JsonNode rerun = callPost("/api/screener/run_preset", """
                {"strategy_id":"%s","as_of":"%s","asset_type":"stock","timeframe":"1d"}
                """.formatted(sid, LAST));
        assertThat(rerun.at("/body/total").asInt()).isEqualTo(1);
    }

    /**
     * M140：ext_ 扩展数据评估面端到端——扩展表管理面（create/ingest）→ 选股条件
     * DSL ext_ 列（严格 PIT：分区恰为 as_of）→ 行装饰（合成列名原键）→ order_by
     * → 未知列 SCREENER-008 loud → 分区缺席 data_not_ready 降级 → overlay_filter
     * 扩展列条件（保存门放行合法扩展列 + Stage 2.5 生效）→ 自选 ext_columns
     * {@code id.field} 显示投影（{@code id__field} 输出键，上游 parse_ext_columns
     * 同形）。收尾清理扩展表与策略覆盖（重跑幂等）。
     */
    @Test
    @Order(33)
    void extEvaluationPlaneEndToEnd() throws Exception {
        String table = "flow_e2e";
        String column = "ext_flow_e2e_净流入";
        // 0) 清场（重跑幂等）：删旧表 + 策略覆盖重置
        Api.call(port, bob, "DELETE", "/api/ext-data/" + table, null);
        Api.call(port, bob, "DELETE", "/api/strategies/config/consecutive_limit_ups", null);

        // 1) 建时序扩展表（中文列名——消毒保留语义的实证面）
        var created = callPost("/api/ext-data", """
                {"id":"%s","label":"净流入端到端","mode":"timeseries",
                 "fields":[{"name":"净流入"},{"name":"备注"}]}
                """.formatted(table));
        assertThat(created.get("status").asInt()).isEqualTo(200);

        // 2) 写 LAST 分区（夹具覆盖三类角色：000001.SZ=88.5 条件命中面；
        //    600001.SH=30.0 preset 连板命中股（overlay 求值面主标的）；
        //    600003.SH=5.0 不命中对照）
        var ingest = callPost("/api/ext-data/" + table + "/ingest", """
                {"rows":[
                  {"symbol":"000001.SZ","净流入":88.5,"备注":"hit"},
                  {"symbol":"600001.SH","净流入":30.0,"备注":"preset-hit"},
                  {"symbol":"600003.SH","净流入":5.0,"备注":"miss"}],
                 "date":"%s"}
                """.formatted(LAST));
        assertThat(ingest.get("status").asInt()).isEqualTo(200);

        // 3) 条件 DSL ext_ 列：严格 PIT（分区恰为 as_of）→ 仅 000001.SZ 命中 +
        //    行装饰合成列名原键（行里的值就是条件用的值）
        JsonNode run = callPost("/api/screener/run", """
                {"conditions":["%s > 50"],"limit":30,"asset_type":"stock",
                 "as_of":"%s"}
                """.formatted(column, LAST));
        assertThat(run.get("status").asInt()).isEqualTo(200);
        assertThat(run.at("/body/total").asInt()).isEqualTo(1);
        assertThat(run.at("/body/rows/0/symbol").asText()).isEqualTo("000001.SZ");
        assertThat(run.at("/body/rows/0/" + column).asDouble()).isEqualTo(88.5);
        assertThat(run.at("/body/data_not_ready").isMissingNode()).isTrue();

        // 4) order_by ext_ 列（降序——行装饰先于排序的自然验证；88.5/30/5 三行）
        JsonNode ordered = callPost("/api/screener/run", """
                {"conditions":["ext_flow_e2e_净流入 > 0"],
                 "order_by":"-ext_flow_e2e_净流入","limit":30,
                 "asset_type":"stock","as_of":"%s"}
                """.formatted(LAST));
        assertThat(ordered.at("/body/rows/0/symbol").asText()).isEqualTo("000001.SZ");
        assertThat(ordered.at("/body/rows/1/symbol").asText()).isEqualTo("600001.SH");
        assertThat(ordered.at("/body/rows/2/symbol").asText()).isEqualTo("600003.SH");

        // 5) 未知扩展列 → 400 SCREENER-008（loud——静默 NaN 等于悄悄放宽条件）
        JsonNode ghost = callPost("/api/screener/run", """
                {"conditions":["ext_ghost_x > 1"],"limit":30,"asset_type":"stock"}
                """);
        assertThat(ghost.get("status").asInt()).isEqualTo(400);
        assertThat(ghost.at("/body/errCode").asText()).isEqualTo("SCREENER-008");

        // 6) 分区缺席（前一交易日无该表分区）→ 0 行 + data_not_ready=["ext_data"]
        JsonNode stale = callPost("/api/screener/run", """
                {"conditions":["%s > 0"],"limit":30,"asset_type":"stock",
                 "as_of":"%s"}
                """.formatted(column, DAYS.get(DAYS.size() - 2)));
        assertThat(stale.get("status").asInt()).isEqualTo(200);
        assertThat(stale.at("/body/total").asInt()).isZero();
        assertThat(stale.at("/body/data_not_ready/0").asText()).isEqualTo("ext_data");

        // 7) overlay 扩展列条件：保存门放行合法扩展列（STRATEGY-005 不再误伤），
        //    恒假阈值 → Stage 2.5 杀死唯一命中 total 1→0；恒真阈值 → 1 不变
        JsonNode baseline = callPost("/api/screener/run_preset", """
                {"strategy_id":"consecutive_limit_ups","as_of":"%s",
                 "asset_type":"stock","timeframe":"1d"}
                """.formatted(LAST));
        assertThat(baseline.at("/body/total").asInt())
                .as("overlay 前基线（无覆盖档）应为 1，rows=%s", baseline.at("/body/rows"))
                .isEqualTo(1);
        var saveExt = callPost("/api/strategies/config", """
                {"strategy_id":"consecutive_limit_ups","overrides":{"overlay_filter":[
                    {"left":"%s","op":">","right":"999999"}]}}
                """.formatted(column));
        assertThat(saveExt.get("status").asInt()).isEqualTo(200);
        JsonNode vetoed = callPost("/api/screener/run_preset", """
                {"strategy_id":"consecutive_limit_ups","as_of":"%s",
                 "asset_type":"stock","timeframe":"1d"}
                """.formatted(LAST));
        assertThat(vetoed.at("/body/total").asInt()).isZero();
        callPost("/api/strategies/config", """
                {"strategy_id":"consecutive_limit_ups","overrides":{"overlay_filter":[
                    {"left":"%s","op":">","right":"-999999"}]}}
                """.formatted(column));
        JsonNode passed = callPost("/api/screener/run_preset", """
                {"strategy_id":"consecutive_limit_ups","as_of":"%s",
                 "asset_type":"stock","timeframe":"1d"}
                """.formatted(LAST));
        assertThat(passed.at("/body/total").asInt()).isEqualTo(1);
        // ④族重置：覆盖回默认态（Order(32) 语义）
        Api.call(port, bob, "DELETE", "/api/strategies/config/consecutive_limit_ups", null);

        // 8) 自选 ext_columns 显示投影：id.field spec → id__field 键（display 轨
        //    ——LAST 分区精确命中；600003.SH 拿到 5.0）。先种自选（本类不依赖
        //    其他类的自选状态；收尾清理）
        var added = callPost("/api/watchlist",
                "{\"symbol\":\"000001.SZ\"}");
        assertThat(added.get("status").asInt()).isEqualTo(200);
        JsonNode watch = Api.call(port, bob, "GET",
                "/api/watchlist/enriched?ext_columns=flow_e2e.净流入", null);
        assertThat(watch.get("status").asInt()).isEqualTo(200);
        boolean sawProjected = false;
        for (JsonNode row : watch.at("/body/rows")) {
            if ("000001.SZ".equals(row.at("/symbol").asText())) {
                assertThat(row.at("/flow_e2e__净流入").asDouble()).isEqualTo(88.5);
                sawProjected = true;
            }
        }
        assertThat(sawProjected).isTrue();
        Api.call(port, bob, "DELETE", "/api/watchlist/000001.SZ", null);

        // 9) 未知投影 spec → 400 WATCHLIST-007（显式投影请求拼错应报错不静默空列）
        JsonNode badSpec = Api.call(port, bob, "GET",
                "/api/watchlist/enriched?ext_columns=ghost.nofield", null);
        assertThat(badSpec.get("status").asInt()).isEqualTo(400);
        assertThat(badSpec.at("/body/errCode").asText()).isEqualTo("WATCHLIST-007");

        // 10) 收尾：删扩展表（评估面恢复空——后续用例不受本表影响）
        var cleanup = Api.call(port, bob, "DELETE", "/api/ext-data/" + table, null);
        assertThat(cleanup.get("status").asInt()).isEqualTo(200);
    }
}
