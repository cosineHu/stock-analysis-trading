package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.testsupport.Api;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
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

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * M25-P2：龙虎榜 HTTP 面契约（`GET /api/market-recap/dragon-tiger`）。
 *
 * <p>锚定 M17-P1 / M19 的行级三字段——{@code concept_list}（fuyao 原样透传）、
 * {@code prev_boards} / {@code ladder_note}（本地 enriched T/T-1/T-2 三分区推导的
 * 连板状态标注）。此前只有 {@code DragonTigerQryExeTest} 的单测，HTTP 契约层零断言：
 * 序列化键名、WireMock 全栈取数链（SYSTEM 池 key → X-api-key）、非交易日回退、
 * 无密钥/上游空三态降级都未被端到端验证过。
 *
 * <p>种子：D3=最近交易日，三只标的在三日内分别构成 连板/窗口/断板 三种形态——
 * 600001 连续 3 板（D1=1/D2=2/D3=3）→「3连板」；600002 D1 板、D2 板、D3 未板
 * （近 3 日 2 涨停日 + 今日未板）→「昨2连板」；600003 D1 未板、D2 板、D3 板 →
 * 今日首板且近 3 日 2 涨停日 →「3天2板」（M19 窗口口径）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MarketRecapDragonTigerFlowTest {

    static final LocalDate D1 = LocalDate.of(2026, 5, 6);
    static final LocalDate D2 = LocalDate.of(2026, 5, 7);
    static final LocalDate D3 = LocalDate.of(2026, 5, 8);

    static final String STREAK = "600001.SH";     // 连续 3 板
    static final String BROKEN = "600002.SH";     // 昨 2 连板，今日未板
    static final String WINDOW = "600003.SH";     // 3 天 2 板（今日首板）

    static final String DRAGON_PATH = "/api/a-share/special-data/dragon-tiger-list";

    static final WireMockServer fuyao = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        fuyao.start();
    }

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("dragon-tiger-flow-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.fuyao.base-url", fuyao::baseUrl);
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.ai.report.enabled", () -> "false");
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
    ParquetKlineRepository klineRepository;

    @Autowired
    ParquetEnrichedRepository enrichedRepository;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    com.cosine.stock.infrastructure.security.SecretCrypto crypto;

    HttpClient alice;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedPartitions();
        // SYSTEM 链供 key（FuyaoKeyResolver：env 缺失 → SYSTEM 池）
        var enc = crypto.encrypt("fk-m25-dragon-key");
        jdbc.update("INSERT INTO sys_data_source_pool (provider, label, ciphertext, iv, "
                        + "auth_tag, key_version, enabled) VALUES ('fuyao','m25-test',?,?,?,?,true)",
                enc.ciphertext(), enc.iv(), enc.authTag(), enc.keyVersion());
        alice = Api.loginClient(port, "m25dragon");
    }

    /** kline 分区（驱动 partitionDatesDesc 的交易日序列）+ enriched 连板计数。 */
    void seedPartitions() {
        List<KlineRow> klines = new ArrayList<>();
        List<EnrichedRow> enriched = new ArrayList<>();
        // 三只标的 × 三日；连板序列决定 ladder_note 形态
        int[][] streaks = {
                // {D1, D2, D3} 连板数
                {1, 2, 3},   // STREAK
                {1, 2, 0},   // BROKEN：今日未板
                {0, 1, 1},   // WINDOW：今日首板 + 近 3 日 2 涨停日
        };
        String[] symbols = {STREAK, BROKEN, WINDOW};
        LocalDate[] days = {D1, D2, D3};
        for (int i = 0; i < symbols.length; i++) {
            for (int d = 0; d < days.length; d++) {
                double close = 10.0 + i + d * 0.5;
                int boards = streaks[i][d];
                double high = boards > 0 ? close * 1.1 : close * 1.01;
                KlineRow raw = new KlineRow(symbols[i], days[d], close * 0.99, high,
                        close * 0.98, close, 1_000_000.0, 5e7);
                klines.add(raw);
                enriched.add(EnrichedRow.builder(raw, raw)
                        .streaks(new LimitStreak(boards, 0))
                        .build());
            }
        }
        klineRepository.upsert(klines);
        enrichedRepository.upsert(enriched);
    }

    private JsonNode dragonTiger(String date) throws Exception {
        String qs = date == null ? "" : "?date=" + date;
        return Api.call(port, alice, "GET", "/api/market-recap/dragon-tiger" + qs);
    }

    /** fuyao 三榜 stub 注册（all/org/hot_money 各一份；行内带 concept_list）。 */
    private void stubBoards(LocalDate date) {
        String all = boardPayload(date, "all", """
                {"thscode":"600001.SH","ticker":"600001","name":"连板股","change":10.0,
                 "net_value":1200.5,"net_rate":8.2,"buy_value":2000.0,"sell_value":800.0,
                 "hot_rank":1,
                 "concept_list":[{"name":"人工智能"},{"name":"算力租赁"}]},
                {"thscode":"600002.SH","ticker":"600002","name":"断板股","change":-2.5,
                 "net_value":-300.0,"net_rate":-1.8,"buy_value":400.0,"sell_value":700.0,
                 "hot_rank":2,"concept_list":[]},
                {"thscode":"600003.SH","ticker":"600003","name":"窗口股","change":10.0,
                 "net_value":900.0,"net_rate":5.1,"buy_value":1500.0,"sell_value":600.0,
                 "hot_rank":3}
                """);
        String org = boardPayload(date, "org", "");
        String hot = """
                {"code":0,"message":"ok","request_id":"req-org","data":{
                  "trade_date":"%s","count":1,"stock_count":1,
                  "hot_money_items":[{"name":"游资A","buying":5000.0,"rows":[
                    {"thscode":"600001.SH","ticker":"600001","name":"连板股","change":10.0,
                     "net_value":1200.5,"net_rate":8.2,"buy_value":2000.0,"sell_value":800.0,
                     "hot_rank":1,"concept_list":[{"name":"人工智能"}]}]}]}}
                """.formatted(date);
        fuyao.stubFor(get(urlPathEqualTo(DRAGON_PATH))
                .withQueryParam("board_type", com.github.tomakehurst.wiremock.client.WireMock.equalTo("all"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(all)));
        fuyao.stubFor(get(urlPathEqualTo(DRAGON_PATH))
                .withQueryParam("board_type", com.github.tomakehurst.wiremock.client.WireMock.equalTo("org"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(org)));
        fuyao.stubFor(get(urlPathEqualTo(DRAGON_PATH))
                .withQueryParam("board_type", com.github.tomakehurst.wiremock.client.WireMock.equalTo("hot_money"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(hot)));
    }

    private static String boardPayload(LocalDate date, String requestId, String items) {
        return """
                {"code":0,"message":"ok","request_id":"req-%s","data":{
                  "trade_date":"%s","count":%d,"stock_count":%d,
                  "stock_items":[%s]}}
                """.formatted(requestId, date, items.isBlank() ? 0 : 3, items.isBlank() ? 0 : 3, items);
    }

    /**
     * 行级三字段全栈：concept_list 透传（空数组 → null 键，不造空列表）、
     * prev_boards/ladder_note 按三分区推导（连续口径优先，窗口口径补位）。
     */
    @Test
    @Order(1)
    void dragonTigerRowLadderFields() throws Exception {
        stubBoards(D3);
        JsonNode resp = dragonTiger(null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/state").asText()).isEqualTo("ok");
        assertThat(resp.at("/body/trade_date").asText()).isEqualTo(D3.toString());

        JsonNode items = resp.at("/body/all/stock_items");
        assertThat(items.size()).isEqualTo(3);

        JsonNode streak = itemOf(items, STREAK);
        assertThat(streak.get("thscode").asText()).isEqualTo(STREAK);
        assertThat(streak.get("prev_boards").asInt()).isEqualTo(2);       // 昨日 2 板
        assertThat(streak.get("ladder_note").asText()).isEqualTo("3连板");  // 今日 3 板
        assertThat(streak.get("concept_list").isArray()).isTrue();
        assertThat(streak.get("concept_list").size()).isEqualTo(2);
        assertThat(streak.at("/concept_list/0").asText()).isEqualTo("人工智能");

        JsonNode broken = itemOf(items, BROKEN);
        assertThat(broken.get("prev_boards").asInt()).isEqualTo(2);
        assertThat(broken.get("ladder_note").asText()).isEqualTo("昨2连板");
        // 上游给空数组 → concept_list 键在但值为 null（如实缺，不造空列表）
        assertThat(broken.has("concept_list")).isTrue();
        assertThat(broken.get("concept_list").isNull()).isTrue();

        JsonNode window = itemOf(items, WINDOW);
        assertThat(window.get("prev_boards").asInt()).isEqualTo(1);   // D2 首板（非连板）
        assertThat(window.get("ladder_note").asText()).isEqualTo("3天2板");   // M19 窗口口径
        // 上游未给 concept_list → 键值为 null
        assertThat(window.has("concept_list")).isTrue();
        assertThat(window.get("concept_list").isNull()).isTrue();

        // 游资榜同一行同样带连板字段（stockItems 共用同一路径）
        JsonNode hotRow = resp.at("/body/hot_money/hot_money_items/0/rows/0");
        assertThat(hotRow.get("thscode").asText()).isEqualTo(STREAK);
        assertThat(hotRow.get("ladder_note").asText()).isEqualTo("3连板");
    }

    /** 历史日：显式 date 直查；昨日形态随目标日变化（T-1/T-2 相对移动）。 */
    @Test
    @Order(2)
    void historicalDateShiftsLadderContext() throws Exception {
        stubBoards(D2);
        JsonNode resp = dragonTiger(D2.toString());
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/trade_date").asText()).isEqualTo(D2.toString());
        JsonNode items = resp.at("/body/all/stock_items");
        // D2：STREAK 今日 2 板、昨日 1 板
        JsonNode streak = itemOf(items, STREAK);
        assertThat(streak.get("prev_boards").asInt()).isEqualTo(1);
        assertThat(streak.get("ladder_note").asText()).isEqualTo("2连板");
        // D2：WINDOW 今日首板，但近 3 日窗口只覆盖 D1(未板)/D2 → 涨停日数 1，
        // 窗口口径不成立 → 回落到「首板」（窗口口径要求 ≥2 个涨停日，D3 才满足）
        JsonNode window = itemOf(items, WINDOW);
        assertThat(window.get("ladder_note").asText()).isEqualTo("首板");
    }

    /**
     * 非交易日回退：目标日上游回 code=1002（caller error）→ 沿本地交易日回退到 D3，
     * state=fallback_prev 如实标注（HTTP 恒 200，不把数据可得性伪装成传输错误）。
     */
    @Test
    @Order(3)
    void nonTradingDayFallsBackAndLabelsState() throws Exception {
        // D3 之后的周六——分区序列里没有它，但显式请求会先打到上游
        LocalDate saturday = D3.plusDays(1);
        // 先注册通用桩，再注册周六专用桩（WireMock 后注册优先匹配，顺序反了会被遮蔽）
        stubBoards(D3);
        fuyao.stubFor(get(urlPathEqualTo(DRAGON_PATH))
                .withQueryParam("board_type", com.github.tomakehurst.wiremock.client.WireMock.equalTo("all"))
                .withQueryParam("date", com.github.tomakehurst.wiremock.client.WireMock.equalTo(saturday.toString()))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":1002,"message":"非交易日","request_id":"req-1002"}
                                """)));
        JsonNode resp = dragonTiger(saturday.toString());
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        // 1002 → 沿本地交易日回退到 D3，state 如实标注回退（不冒充 ok）
        assertThat(resp.at("/body/state").asText()).isEqualTo("fallback_prev");
        assertThat(resp.at("/body/requested_date").asText()).isEqualTo(saturday.toString());
        assertThat(resp.at("/body/trade_date").asText()).isEqualTo(D3.toString());
        assertThat(resp.at("/body/all/stock_items").size()).isEqualTo(3);
    }

    /** 上游全部空（无 stub → 404 caller error）→ no_data，不是 500。 */
    @Test
    @Order(4)
    void emptyUpstreamYieldsNoDataState() throws Exception {
        // 用一个 WireMock 不认识的路径无法触发；改为 stub 返回空 stock_items
        fuyao.resetAll();
        fuyao.stubFor(get(urlPathEqualTo(DRAGON_PATH))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r","data":{
                                  "trade_date":null,"count":0,"stock_count":0,"stock_items":[]}}
                                """)));
        JsonNode resp = dragonTiger(null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/state").asText()).isEqualTo("no_data");
    }

    /** 非法 date 格式 → 400（与上游同语义）；未登录 → 401。 */
    @Test
    @Order(5)
    void badDateAndAnonymous() throws Exception {
        JsonNode bad = dragonTiger("not-a-date");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        JsonNode anon = Api.call(port, Api.newClient(), "GET", "/api/market-recap/dragon-tiger");
        assertThat(anon.get("status").asInt()).isEqualTo(401);
    }

    private static JsonNode itemOf(JsonNode items, String symbol) {
        for (JsonNode it : items) {
            if (symbol.equals(it.path("thscode").asText())) {
                return it;
            }
        }
        throw new AssertionError("row not found: " + symbol);
    }
}
