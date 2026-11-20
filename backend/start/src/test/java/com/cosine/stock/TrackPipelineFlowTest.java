package com.cosine.stock;

import com.cosine.stock.app.track.TrackPipelineListener;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 注册跟踪全链路（票 M4-09 管道回调接缝）：seed enriched fixture（真实价格序列，
 * 指标由计算器现算）→ /api/track/registrations 注册（参数快照）→ 直接种
 * {@link TrackPipelineListener#onPipelineSucceeded}（PipelineJobRunner 同一接缝）
 * → 断言 track 三表追加。验收点：
 * <ul>
 *   <li><b>全链路</b>：净值（85 日曲线含回补）+ 持仓（末日 000002.SZ 在场）+
 *       信号流水（600001.SH BUY/SELL 往返、000002.SZ BUY 持有）三表落库；</li>
 *   <li><b>幂等/覆盖</b>：同交易日重跑不重复记账（行数不变），当日点被破坏后
 *       重跑修复（upsert 覆盖当日点语义）；</li>
 *   <li><b>停跑与隔离</b>：PAUSED 注册不在引擎扫描面；快照损坏的单注册异常被
 *       隔离（其他注册照常记账）；bob/alice 注册互不可见（user_id 隔离）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TrackPipelineFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final String FLAT_SYMBOL = "600001.SH";    // D61 金叉入场 → D72 死叉出场
    static final String HELD_SYMBOL = "000002.SZ";    // D65 金叉入场 → 持有至区间末
    static final int TOTAL_DAYS = 85;

    /** enriched 最新交易日 = 回调交易日（管道 SUCCEEDED 当日）。 */
    static final LocalDate TRADE_DATE = tradingDays(LocalDate.of(2026, 6, 1), TOTAL_DAYS)
            .get(TOTAL_DAYS - 1);

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("track-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static final WireMockServer FUYAO = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        FUYAO.start();
        // WireMock.get 显式限定：类内 get(HttpClient,String) 辅助方法遮蔽同名静态导入
        FUYAO.stubFor(WireMock.get(
                        urlPathEqualTo("/api/a-share/auction/snapshot"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":3002,\"message\":\"data not ready yet\","
                                + "\"request_id\":\"r\",\"data\":null}")));
    }

    @AfterAll
    static void stopMocks() {
        FUYAO.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "true");   // 回调总门（本票被测态）
        registry.add("app.pipeline.check-interval-sec", () -> "3600");
        // 测试时钟推到 pre-market 窗口后（防调度器启动真实跑管道——本票直种 listener）
        registry.add("app.pipeline.pre-market-start", () -> "09:25");
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.data.fuyao.base-url", FUYAO::baseUrl);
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
    TrackPipelineListener listener;

    @Autowired
    ParquetEnrichedRepository enrichedRepository;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    UserRepository userRepository;

    HttpClient alice;
    HttpClient bob;
    long aliceId;
    long bobId;
    long brokenReg;     // alice 快照损坏注册（异常隔离注入点，id 最先）
    long aliceReg;      // alice 正常注册（显式 start_date）
    long bobReg;        // bob 正常注册（默认起始日 = 回填 created_at）

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        alice = Api.loginClient(port, "trackalice");
        bob = Api.loginClient(port, "trackbob");
        aliceId = userId("trackalice");
        bobId = userId("trackbob");
    }

    // ---------------- fixture ----------------

    /** 85 交易日 enriched 序列：平台期（MA 汇聚无交叉）→ 跳升金叉 → 回落死叉。 */
    void seedEnriched() {
        List<LocalDate> days = tradingDays(LocalDate.of(2026, 6, 1), TOTAL_DAYS);
        // jump 幅度取 +9%（B 组 #11 封板闸语义：+10% 整构成真实涨停，close_t 买入
        // 会被正确拦截——合成夹具不模拟触板形态，跳升段 +9% 保持 MA 交叉时点不变）
        seed(FLAT_SYMBOL, days, 10.0, 10.9, 9.0, 61, 71, 3_000_000.0);
        seed(HELD_SYMBOL, days, 20.0, 21.8, 22.0, 65, TOTAL_DAYS + 1, 3_000_000.0);
    }

    /**
     * 单标的分段序列：close=base（i &lt; jumpDay）→ jump（jumpDay ≤ i &lt; dropDay）→
     * drop（i ≥ dropDay；dropDay &gt; 区间 = 无回落段，持有至末日）。jumpDay 当日
     * 放量（量比 ≥1.2 金叉量能门），平台期 ma5=ma20 无交叉。
     */
    void seed(String symbol, List<LocalDate> days, double base, double jump, double drop,
              int jumpDay, int dropDay, double spikeVolume) {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= days.size(); i++) {
            LocalDate date = days.get(i - 1);
            double close = i < jumpDay ? base : (i < dropDay ? jump : drop);
            double volume = i == jumpDay ? spikeVolume : 1_000_000.0;
            KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01,
                    close * 0.99, close, volume, volume * close);
            rows.add(EnrichedRow.builder(raw, raw).turnoverRate(5.0).build());
        }
        enrichedRepository.upsert(rows);
    }

    static List<LocalDate> tradingDays(LocalDate first, int count) {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = first;
        while (days.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    // ---------------- 流程 ----------------

    @Test
    @Order(1)
    void pipelineCallbackBooksThreeTablesEndToEnd() throws Exception {
        // 注册（fail-closed 校验面在 TrackRegistrationExeTest 收口；此处走真实 HTTP）
        brokenReg = register(alice, """
                {"strategy_ref":"ma_golden_cross","symbols":["%s"],"start_date":"2026-06-01"}
                """.formatted(FLAT_SYMBOL));
        aliceReg = register(alice, """
                {"strategy_ref":"ma_golden_cross","symbols":["%s","%s"],"start_date":"2026-06-01"}
                """.formatted(FLAT_SYMBOL, HELD_SYMBOL));
        bobReg = register(bob, """
                {"strategy_ref":"ma_golden_cross","symbols":["%s"]}
                """.formatted(FLAT_SYMBOL));
        // bob 默认起始日路径：created_at 回填到 fixture 之前（注册创建日即回补起点）
        jdbc.update("UPDATE track_registrations SET created_at = '2026-03-01T00:00:00Z' WHERE id = ?",
                bobReg);
        // 异常隔离注入点：id 最先的注册快照损坏（jsonb 合法但形状非法 → 执行期
        // parse 抛 BizException → 整轮继续；非法 JSON 文本会被 jsonb 列直接拒收）
        jdbc.update("UPDATE track_registrations SET params = '[]' WHERE id = ?", brokenReg);

        listener.onPipelineSucceeded("post-market", TRADE_DATE);

        // 三表追加：回补全历史（start_date 起逐日一点）
        long runDays = count("SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?", aliceReg);
        assertThat(runDays).isEqualTo(TOTAL_DAYS);
        long signalCount = count("SELECT COUNT(*) FROM track_signals WHERE registration_id = ?", aliceReg);
        assertThat(signalCount).isEqualTo(3);   // 600001 BUY+SELL、000002 BUY（持有）

        // 净值序列：升序 + 末点为记账后净值（有成交 → 不再是初始资金）
        JsonNode equity = get(alice, "/api/track/registrations/" + aliceReg + "/equity");
        assertThat(equity.get("status").asInt()).isEqualTo(200);
        JsonNode points = equity.at("/body/data/points");
        assertThat(points.size()).isEqualTo(TOTAL_DAYS);
        assertThat(points.get(0).at("/date").asText()).isEqualTo("2026-06-01");
        assertThat(points.get(TOTAL_DAYS - 1).at("/date").asText()).isEqualTo(TRADE_DATE.toString());
        double finalValue = points.get(TOTAL_DAYS - 1).at("/value").asDouble();
        assertThat(finalValue).isNotEqualTo(1_000_000.0);   // 已成交 → 净值偏离初始资金

        // 当前持仓：末日 000002.SZ 在场（入场日 D65 = 第 65 个交易日）
        LocalDate entryDay = tradingDays(LocalDate.of(2026, 6, 1), TOTAL_DAYS).get(64);
        JsonNode positions = get(alice, "/api/track/registrations/" + aliceReg + "/positions");
        assertThat(positions.at("/body/data/as_of").asText()).isEqualTo(TRADE_DATE.toString());
        JsonNode holdings = positions.at("/body/data/positions");
        assertThat(holdings).hasSize(1);
        assertThat(holdings.get(0).at("/symbol").asText()).isEqualTo(HELD_SYMBOL);
        assertThat(holdings.get(0).at("/entry_date").asText()).isEqualTo(entryDay.toString());
        assertThat(holdings.get(0).at("/shares").asDouble()).isGreaterThan(0);
        assertThat(positions.at("/body/data/positions_count").asInt()).isEqualTo(1);

        // 信号流水：600001.SH D61 BUY → D72 SELL；000002.SZ D65 BUY
        JsonNode signals = get(alice, "/api/track/registrations/" + aliceReg + "/signals");
        JsonNode rows = signals.at("/body/data/signals");
        assertThat(rows).hasSize(3);
        List<String> triples = new ArrayList<>();
        for (JsonNode row : rows) {
            triples.add(row.get("trade_date").asText() + "|" + row.get("symbol").asText()
                    + "|" + row.get("direction").asText());
        }
        LocalDate buyFlat = tradingDays(LocalDate.of(2026, 6, 1), TOTAL_DAYS).get(60);
        LocalDate sellFlat = tradingDays(LocalDate.of(2026, 6, 1), TOTAL_DAYS).get(71);
        assertThat(triples).contains(
                buyFlat + "|" + FLAT_SYMBOL + "|BUY",
                sellFlat + "|" + FLAT_SYMBOL + "|SELL",
                entryDay + "|" + HELD_SYMBOL + "|BUY");
        // SELL 明细携带退出原因/盈亏（观察页复盘面）
        JsonNode sell = rows.get(0);
        assertThat(sell.at("/detail/reason").asText()).isEqualTo("signal");

        // bob 注册（默认起始日 = 回填 created_at）独立记账——多注册同一回调面
        assertThat(count("SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?", bobReg))
                .isEqualTo(TOTAL_DAYS);

        // 损坏注册被隔离：零记账且未拖垮上述两注册（整轮继续）
        assertThat(count("SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?", brokenReg))
                .isZero();
        assertThat(listener.status().get("last_failed")).isEqualTo(1);
    }

    @Test
    @Order(2)
    void sameDayRerunIsIdempotentAndRepairsTodayPoint() {
        long runsBefore = count("SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?", aliceReg);
        long signalsBefore = count("SELECT COUNT(*) FROM track_signals WHERE registration_id = ?", aliceReg);

        // 破坏当日点 + 删除当日信号（模拟下游脏写）→ 重跑应覆盖修复而非追加
        jdbc.update("UPDATE track_daily_runs SET equity = '{\"value\":-99999.0}' "
                        + "WHERE registration_id = ? AND trade_date = ?", aliceReg, TRADE_DATE);
        jdbc.update("DELETE FROM track_signals WHERE registration_id = ? AND trade_date = ?",
                aliceReg, TRADE_DATE);

        listener.onPipelineSucceeded("post-market", TRADE_DATE);

        // 幂等：行数不变（同交易日重跑不重复记账）
        assertThat(count("SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?", aliceReg))
                .isEqualTo(runsBefore);
        assertThat(count("SELECT COUNT(*) FROM track_signals WHERE registration_id = ?", aliceReg))
                .isEqualTo(signalsBefore);
        // 覆盖当日点：被破坏的净值被重跑修复（upsert 覆盖，非跳过）
        String equity = jdbc.queryForObject(
                "SELECT equity::text FROM track_daily_runs WHERE registration_id = ? AND trade_date = ?",
                String.class, aliceReg, TRADE_DATE);
        assertThat(equity).contains("value").doesNotContain("-99999");
        assertThat(equity.contains("-99999.0")).isFalse();
        // 当日信号腿随替换恢复（当日无成交腿 → 计数为替换后的既有总量不变）
        assertThat(count("SELECT COUNT(*) FROM track_signals WHERE registration_id = ?",
                aliceReg)).isEqualTo(signalsBefore);
    }

    @Test
    @Order(3)
    void pausedRegistrationStopsRunning() throws Exception {
        long runsBefore = count("SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?", aliceReg);

        // pause 走 HTTP（启停面）→ 引擎扫描面（activeForAllUsers）不再包含
        JsonNode paused = Api.call(port, alice, "POST", "/api/track/registrations/" + aliceReg + "/pause", "");
        assertThat(paused.at("/body/data/status").asText()).isEqualTo("PAUSED");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM track_registrations WHERE id = ?", String.class, aliceReg))
                .isEqualTo("PAUSED");

        listener.onPipelineSucceeded("post-market", TRADE_DATE);
        assertThat(count("SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?", aliceReg))
                .isEqualTo(runsBefore);   // 暂停即停跑：零新增记账

        JsonNode resumed = Api.call(port, alice, "POST", "/api/track/registrations/" + aliceReg + "/resume", "");
        assertThat(resumed.at("/body/data/status").asText()).isEqualTo("ACTIVE");
    }

    @Test
    @Order(4)
    void registrationQueriesAreUserIsolated() throws Exception {
        // alice 读 bob 注册 → 400 TRACK-006；反向亦然（跨用户 id 不可见）
        JsonNode crossA = get(alice, "/api/track/registrations/" + bobReg + "/equity");
        assertThat(crossA.get("status").asInt()).isEqualTo(400);
        assertThat(crossA.at("/body/errCode").asText()).isEqualTo("TRACK-006");
        JsonNode crossB = get(bob, "/api/track/registrations/" + aliceReg + "/positions");
        assertThat(crossB.get("status").asInt()).isEqualTo(400);
        // 列表只含本人注册
        JsonNode aliceList = get(alice, "/api/track/registrations");
        assertThat(aliceList.at("/body/data").size()).isEqualTo(2);   // brokenReg + aliceReg
        JsonNode bobList = get(bob, "/api/track/registrations");
        assertThat(bobList.at("/body/data").size()).isEqualTo(1);
        // 注销（DELETE）走 HTTP 且级联：bob 注销后三表无残行
        assertThat(Api.call(port, bob, "DELETE", "/api/track/registrations/" + bobReg, "").get("status").asInt())
                .isEqualTo(200);
        assertThat(count("SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?", bobReg))
                .isZero();
        assertThat(count("SELECT COUNT(*) FROM track_signals WHERE registration_id = ?", bobReg))
                .isZero();
    }

    /**
     * M33：GET /registrations/{id} 明细（移动端 TrackPage 注册卡数据源）——
     * 白名单 VO 键 + params 快照整体回吐；快照损坏（外部脏写）不拖垮明细：
     * params=null + params_broken 如实标记（降级亮姿态，不冒充）。
     * 路径定位不存在 → 400 TRACK-006（与跨用户同码同径）。
     */
    @Test
    @Order(5)
    void registrationDetailProjectsVoSnapshotAndDegradesBrokenParams() throws Exception {
        JsonNode detail = get(alice, "/api/track/registrations/" + aliceReg).at("/body/data");
        assertThat(detail.get("id").asLong()).isEqualTo(aliceReg);
        assertThat(detail.get("user_id").asLong()).isEqualTo(aliceId);
        assertThat(detail.get("strategy_ref").asText()).isEqualTo("ma_golden_cross");
        assertThat(detail.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(detail.get("created_at").asText()).isNotBlank();
        assertThat(detail.get("updated_at").asText()).isNotBlank();
        // params 快照整体回吐（读侧整体解析，不经列拆解）
        assertThat(detail.at("/params/strategy_ref").asText()).isEqualTo("ma_golden_cross");
        assertThat(detail.at("/params/symbols").size()).isEqualTo(2);
        assertThat(detail.at("/params/start_date").asText()).isEqualTo("2026-06-01");

        // @BeforeAll 注入的快照损坏注册：明细降级不炸
        JsonNode broken = get(alice, "/api/track/registrations/" + brokenReg).at("/body/data");
        assertThat(broken.get("params").isNull()).isTrue();
        assertThat(broken.get("params_broken").asBoolean()).isTrue();

        // 不存在 id：400 TRACK-006（find() 与跨用户共径）。Api.call 纯字面量形态
        // 让覆盖脚本收锚（数字段归一 * ↔ 后端 {id}；helper+拼接形态收不到）
        JsonNode missing = Api.call(port, alice, "GET", "/api/track/registrations/999999");
        assertThat(missing.get("status").asInt()).isEqualTo(400);
        assertThat(missing.at("/body/errCode").asText()).isEqualTo("TRACK-006");
    }

    // ---------------- helpers ----------------

    long register(HttpClient client, String body) throws Exception {
        JsonNode created = Api.call(port, client, "POST", "/api/track/registrations", body);
        assertThat(created.get("status").asInt()).isEqualTo(200);
        return created.at("/body/data/id").asLong();
    }

    JsonNode get(HttpClient client, String path) throws Exception {
        return Api.call(port, client, "GET", path, "");
    }

    long count(String sql, Object... args) {
        Long result = jdbc.queryForObject(sql, Long.class, args);
        return result == null ? 0L : result;
    }

    long userId(String username) {
        return userRepository.findByUsername(username).orElseThrow().getId();
    }
}
