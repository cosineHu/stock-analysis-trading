package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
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
import static org.assertj.core.api.Assertions.within;

/**
 * S1（票 M3-07）：abnormal 双端点形状 + 鉴权——
 *
 * <ul>
 *   <li><b>overview</b>（§2.7 → vendored api.ts L853-867 消费形状）：3d/10d/30d
 *       窗口接近度过滤排序、status 三态计数、rules 规则表、min_closeness/limit
 *       参数语义、includes_today=false 的快照实时叠加（rt_delta）；</li>
 *   <li><b>intraday</b>（api.ts L870-889 消费形状）：七类信号词表/优先级行序/
 *       counts chips、limit 截断、null 保留（vol_ratio_5d 缺 5 日基线 → null）；</li>
 *   <li><b>鉴权</b>：全市场视图登录即可读，未登录 401；参数越界 400。</li>
 * </ul>
 * 检测口径复用票06 {@code AbnormalMoves} 纯函数（域单测已在票06 对拍，不重写）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AbnormalApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final LocalDate LAST = LocalDate.of(2026, 7, 10);   // enriched 最新交易日

    static final String TRIG = "600200.SH";     // 3d +21% → closeness 1.05 triggered
    static final String EDGE = "600100.SH";     // 3d +15% → closeness 0.75 edge（快照叠加后 1.0）
    static final String BROKEN = "600300.SH";   // 最高触涨停未封住 → broken；3d +10% → watch
    static final String LOCKED = "600500.SH";   // 连板锁板 → limit_up；3d +10% → watch
    static final String RECOVERY = "000003.SZ"; // 触跌停收回收阳 → recovery
    static final String SURGE = "000002.SZ";    // 量比 2.5 → volume_surge（6 bar 供 5 日基线）
    static final String NEWHIGH = "600400.SH";  // 收盘创 60 日新高 → new_high
    static final String FLAT = "000001.SZ";     // 平价：零接近度被 min_closeness 滤出

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("abnormal-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 假 fuyao（本测试类不消费 fuyao 面；占位阻断外呼——安全红线：测试不出外网）。 */
    static final WireMockServer FUYAO = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        FUYAO.start();
    }

    @AfterAll
    static void stopMocks() {
        FUYAO.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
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
    ParquetEnrichedRepository enrichedRepository;

    @Autowired
    com.cosine.stock.app.realtime.executor.SnapshotCache snapshotCache;

    HttpClient alice;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        alice = loginClient("abnview");
    }

    // ---------------- 种子 ----------------

    void seedEnriched() {
        // 触发/边缘：4 根渐进 bar（单日涨幅 <10% 不触板——炸板/翘板信号不误入；
        // 3d 动量分别 21%/15%）。10d/30d 缺历史不产出
        seedBars(TRIG, 4, i -> switch (i) {
            case 2 -> 10.7;
            case 3 -> 11.4;
            case 4 -> 12.1;
            default -> 10.0;
        }, i -> 0);
        seedBars(EDGE, 4, i -> switch (i) {
            case 2 -> 10.5;
            case 3 -> 11.0;
            case 4 -> 11.5;
            default -> 10.0;
        }, i -> 0);
        seedBars(BROKEN, i -> i == 5 ? 11.0 : 10.0, i -> 0);
        seedBars(LOCKED, i -> i == 5 ? 11.0 : 10.0, i -> i == 5 ? 1 : 0);
        seedBars(FLAT, i -> 20.0, i -> 0);
        // 翘板：日5 触跌停价（昨收 20 → 18.00）收回且收阳
        seedRecovery();
        // 放量：6 根 bar（量比 5 日基线）尾日 2.5 倍
        seedSurge();
        // 60 日收盘价节节新高
        seedNewHigh();
    }

    /** 通用种子：count 根工作日 bar（open=close×0.995/high=close×1.01/low=close×0.99）。 */
    void seedBars(String symbol, int count, java.util.function.IntToDoubleFunction closeAt,
                  java.util.function.IntUnaryOperator streakUps) {
        List<EnrichedRow> rows = new ArrayList<>();
        List<LocalDate> days = businessDaysEndingLast(count);
        for (int i = 1; i <= days.size(); i++) {
            LocalDate date = days.get(i - 1);
            double close = closeAt.applyAsDouble(i);
            int streak = streakUps.applyAsInt(i);
            double high = streak > 0 ? close : close * 1.01;
            rows.add(row(symbol, date, close * 0.995, high, close * 0.99, close,
                    1_000_000.0 + i * 1000.0, 5e8 + i * 1e5, streak, 0));
        }
        enrichedRepository.upsert(rows);
    }

    void seedBars(String symbol, java.util.function.IntToDoubleFunction closeAt,
                  java.util.function.IntUnaryOperator streakUps) {
        seedBars(symbol, 5, closeAt, streakUps);
    }

    /** 翘板种子：日5 low=17.99 触及跌停价 18.00、收阳（open 19.5 → close 19.8）、未跌停。 */
    void seedRecovery() {
        List<EnrichedRow> rows = new ArrayList<>();
        List<LocalDate> days = businessDaysEndingLast(5);
        for (int i = 1; i <= 4; i++) {
            rows.add(row(RECOVERY, days.get(i - 1), 19.9, 20.2, 19.8, 20.0,
                    1_000_000.0 + i * 1000.0, 5e8, 0, 0));
        }
        rows.add(row(RECOVERY, days.get(4), 19.5, 20.0, 17.99, 19.8,
                1_005_000.0, 5e8 + 5 * 1e5, 0, 0));
        enrichedRepository.upsert(rows);
    }

    /** 放量种子：6 根 bar、尾日量 2.5e6（前 5 日 1e6 → 量比 2.5 ≥ 2）。 */
    void seedSurge() {
        List<EnrichedRow> rows = new ArrayList<>();
        List<LocalDate> days = businessDaysEndingLast(6);
        for (int i = 1; i <= days.size(); i++) {
            double volume = i == days.size() ? 2_500_000.0 : 1_000_000.0;
            rows.add(row(SURGE, days.get(i - 1), 9.95, 10.1, 9.9, 10.0,
                    volume, 5e8, 0, 0));
        }
        enrichedRepository.upsert(rows);
    }

    /** 60 日节节新高种子：close = 10 + 0.1×(i−1)，末日 15.9 即 60 日收盘最高。 */
    void seedNewHigh() {
        List<EnrichedRow> rows = new ArrayList<>();
        List<LocalDate> days = businessDaysEndingLast(60);
        for (int i = 1; i <= days.size(); i++) {
            double close = 10 + 0.1 * (i - 1);
            rows.add(row(NEWHIGH, days.get(i - 1), close * 0.995, close * 1.01,
                    close * 0.99, close, 1_000_000.0, 5e8, 0, 0));
        }
        enrichedRepository.upsert(rows);
    }

    static EnrichedRow row(String symbol, LocalDate date, double open, double high, double low,
                           double close, double volume, double amount, int ups, int downs) {
        KlineRow raw = new KlineRow(symbol, date, open, high, low, close, volume, amount);
        return EnrichedRow.builder(raw, raw)
                .streaks(new LimitStreak(ups, downs))
                .turnoverRate(5.0)
                .build();
    }

    /** 截至 LAST 的工作日序列（升序；跳过周末）。 */
    static List<LocalDate> businessDaysEndingLast(int count) {
        List<LocalDate> out = new ArrayList<>(count);
        LocalDate day = LAST;
        while (out.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                out.add(day);
            }
            day = day.minusDays(1);
        }
        java.util.Collections.reverse(out);
        return out;
    }

    // ---------------- HTTP helpers ----------------

    HttpClient loginClient(String username) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        call(client, "POST", "/api/auth/register",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}");
        JsonNode login = call(client, "POST", "/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}");
        if (login.get("status").asInt() != 200) {
            throw new IllegalStateException("login failed for " + username);
        }
        return client;
    }

    JsonNode call(HttpClient client, String method, String path) throws Exception {
        return call(client, method, path, null);
    }

    JsonNode call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(bodyOrEmpty(jsonBody)));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String body = raw.body() == null || raw.body().isEmpty() ? "null" : raw.body();
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + body + "}");
    }

    private static String bodyOrEmpty(String jsonBody) {
        return jsonBody == null ? "" : jsonBody;
    }

    // ---------------- 用例 ----------------

    @Test
    @Order(1)
    void unauthenticatedRejectedAndParamsValidated() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(call(anon, "GET", "/api/abnormal/overview", null).get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "GET", "/api/abnormal/intraday", null).get("status").asInt()).isEqualTo(401);

        // 参数越界（TSP FastAPI Query ge/le → 本仓 400 MONITOR-013）
        assertThat(call(alice, "GET", "/api/abnormal/overview?min_closeness=1.5", null)
                .get("status").asInt()).isEqualTo(400);
        assertThat(call(alice, "GET", "/api/abnormal/overview?min_closeness=-0.1", null)
                .get("status").asInt()).isEqualTo(400);
        assertThat(call(alice, "GET", "/api/abnormal/overview?limit=0", null)
                .get("status").asInt()).isEqualTo(400);
        assertThat(call(alice, "GET", "/api/abnormal/overview?limit=1001", null)
                .get("status").asInt()).isEqualTo(400);
        assertThat(call(alice, "GET", "/api/abnormal/intraday?limit=0", null)
                .get("status").asInt()).isEqualTo(400);
        assertThat(call(alice, "GET", "/api/abnormal/intraday?limit=2001", null)
                .get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(2)
    void overviewShapeFiltersSortsAndCounts() throws Exception {
        JsonNode body = call(alice, "GET", "/api/abnormal/overview", null);
        assertThat(body.get("status").asInt()).isEqualTo(200);
        JsonNode payload = body.get("body");

        // 顶层形状（api.ts AbnormalOverview L853-867 逐键）
        assertThat(payload.get("asof").isNumber()).isTrue();
        assertThat(payload.get("cache_date").asText()).isEqualTo(LAST.toString());
        assertThat(payload.get("bench_rt_pct").asDouble()).isCloseTo(0.0, within(1e-9));
        assertThat(payload.get("includes_today").asBoolean()).isFalse();
        assertThat(payload.at("/counts/triggered").asInt()).isEqualTo(1);
        assertThat(payload.at("/counts/edge").asInt()).isEqualTo(1);
        assertThat(payload.at("/counts/watch").asInt()).isEqualTo(2);

        // 规则表（TSP RULES_META 镜像：三板块 × 3d/10d/30d 双侧阈值 + note）
        JsonNode rules = payload.get("rules");
        assertThat(rules).hasSize(3);
        assertThat(rules.get(0).get("board").asText()).isEqualTo("主板");
        assertThat(rules.get(0).get("st").asBoolean()).isFalse();
        assertThat(rules.at("/0/thresholds/3d/up").asDouble()).isCloseTo(0.20, within(1e-9));
        assertThat(rules.at("/0/thresholds/10d/down").asDouble()).isCloseTo(0.50, within(1e-9));
        assertThat(rules.at("/0/thresholds/30d/up").asDouble()).isCloseTo(2.00, within(1e-9));
        assertThat(rules.get(0).get("note").asText()).isNotBlank();
        assertThat(rules.get(1).get("board").asText()).isEqualTo("创业板/科创板");
        assertThat(rules.at("/1/thresholds/3d/up").asDouble()).isCloseTo(0.30, within(1e-9));
        assertThat(rules.get(2).get("board").asText()).isEqualTo("北交所");
        assertThat(rules.at("/2/thresholds/3d/up").asDouble()).isCloseTo(0.40, within(1e-9));

        // 行序 = max_closeness 降序；平级 symbol 升序
        List<String> symbols = new ArrayList<>();
        payload.get("rows").forEach(r -> symbols.add(r.get("symbol").asText()));
        assertThat(symbols).containsExactly(TRIG, EDGE, BROKEN, LOCKED);

        // 行形状（AbnormalRow L840-851 逐键）+ 缺历史窗口不产出（10d/30d null 缺席）
        JsonNode trig = payload.get("rows").get(0);
        assertThat(trig.get("board").asText()).isEqualTo("主板");
        assertThat(trig.get("st").asBoolean()).isFalse();
        assertThat(trig.get("close").asDouble()).isCloseTo(12.1, within(1e-9));
        // rt_pct = enriched 当日涨跌幅（末日 +6.14%，小数制）
        assertThat(trig.get("rt_pct").asDouble()).isCloseTo(12.1 / 11.4 - 1, within(1e-6));
        assertThat(trig.get("windows")).hasSize(1);
        assertThat(trig.at("/windows/3d/value").asDouble()).isCloseTo(0.21, within(1e-6));
        assertThat(trig.at("/windows/3d/threshold").asDouble()).isCloseTo(0.20, within(1e-9));
        assertThat(trig.at("/windows/3d/closeness").asDouble()).isCloseTo(1.05, within(1e-6));
        assertThat(trig.get("max_closeness").asDouble()).isCloseTo(1.05, within(1e-6));
        assertThat(trig.get("status").asText()).isEqualTo("triggered");

        JsonNode edge = payload.get("rows").get(1);
        assertThat(edge.get("status").asText()).isEqualTo("edge");
        assertThat(edge.get("name").isNull()).isTrue();   // 无快照：名称不造（enriched 无名称列）
        assertThat(edge.at("/windows/3d/closeness").asDouble()).isCloseTo(0.75, within(1e-6));
        assertThat(edge.get("windows").has("10d")).isFalse();

        assertThat(payload.get("rows").get(2).get("status").asText()).isEqualTo("watch");
        assertThat(payload.get("rows").get(3).get("symbol").asText()).isEqualTo(LOCKED);

        // 平价标的被 min_closeness 滤出
        assertThat(symbols).doesNotContain(FLAT, SURGE, NEWHIGH, RECOVERY);
    }

    @Test
    @Order(3)
    void overviewMinClosenessAndLimitSemantics() throws Exception {
        // min_closeness=0.8 → 仅触发标的；counts 随过滤收窄（TSP counts 于过滤后统计）
        JsonNode tight = call(alice, "GET", "/api/abnormal/overview?min_closeness=0.8", null);
        assertThat(tight.at("/body/rows").size()).isEqualTo(1);
        assertThat(tight.at("/body/rows/0/symbol").asText()).isEqualTo(TRIG);
        assertThat(tight.at("/body/counts/triggered").asInt()).isEqualTo(1);
        assertThat(tight.at("/body/counts/edge").asInt()).isZero();

        // limit 截断行不截计数（TSP 同序）
        JsonNode limited = call(alice, "GET", "/api/abnormal/overview?min_closeness=0.5&limit=2", null);
        assertThat(limited.at("/body/rows").size()).isEqualTo(2);
        assertThat(limited.at("/body/rows/0/symbol").asText()).isEqualTo(TRIG);
        assertThat(limited.at("/body/rows/1/symbol").asText()).isEqualTo(EDGE);
        assertThat(limited.at("/body/counts/watch").asInt()).isEqualTo(2);

        // min_closeness=1.0（合法上界）→ 仅触发态存活（edge/watch 被滤出；
        // 触发态 seed 的 closeness ≥1.0，合法 mc 区间内构造不出全空行——如实声明）
        JsonNode atLimit = call(alice, "GET", "/api/abnormal/overview?min_closeness=1.0", null);
        assertThat(atLimit.get("status").asInt()).isEqualTo(200);
        assertThat(atLimit.at("/body/rows").size()).isEqualTo(1);
        assertThat(atLimit.at("/body/rows/0/symbol").asText()).isEqualTo(TRIG);
        assertThat(atLimit.at("/body/counts/triggered").asInt()).isEqualTo(1);
        assertThat(atLimit.at("/body/counts/edge").asInt()).isZero();
        assertThat(atLimit.at("/body/counts/watch").asInt()).isZero();
    }

    @Test
    @Order(4)
    void overviewOverlaysLiveSnapshotWhenEnrichedLacksToday() throws Exception {
        // 盘中（includes_today=false）：快照活值叠加 rt_delta（15% + 6% ≈ 21% → closeness ≈1.05）
        // 注：刻意避开 closeness=1.0 边界——status 判定用未取整原始值（TSP _status_of 同语义）
        snapshotCache.replaceAll(List.of(new com.cosine.stock.domain.market.SnapshotQuote(
                EDGE, "边缘股", 12.0, 11.32, null, null, null, null, null,
                6.0, System.currentTimeMillis())));
        try {
            JsonNode body = call(alice, "GET", "/api/abnormal/overview", null);
            JsonNode edge = null;
            for (JsonNode r : body.get("body").get("rows")) {
                if (EDGE.equals(r.get("symbol").asText())) {
                    edge = r;
                }
            }
            assertThat(edge).isNotNull();
            assertThat(edge.get("status").asText()).isEqualTo("triggered");   // 0.75 → ~1.05
            assertThat(edge.get("close").asDouble()).isCloseTo(12.0, within(1e-9));   // 快照活值
            assertThat(edge.get("rt_pct").asDouble()).isCloseTo(0.06, within(1e-9));
            assertThat(edge.get("name").asText()).isEqualTo("边缘股");
            assertThat(edge.at("/windows/3d/value").asDouble()).isCloseTo(0.21, within(1e-6));
            assertThat(edge.at("/windows/3d/closeness").asDouble()).isCloseTo(1.05, within(1e-6));
            assertThat(body.at("/body/counts/triggered").asInt()).isEqualTo(2);
        } finally {
            snapshotCache.replaceAll(List.of());
        }
    }

    @Test
    @Order(5)
    void intradayShapeSignalsPriorityAndCounts() throws Exception {
        JsonNode body = call(alice, "GET", "/api/abnormal/intraday", null);
        assertThat(body.get("status").asInt()).isEqualTo(200);
        JsonNode payload = body.get("body");

        assertThat(payload.get("cache_date").asText()).isEqualTo(LAST.toString());
        // counts（chips 面，api.ts Partial<Record<IntradaySignalKey, number>> 全键产出）
        assertThat(payload.at("/counts/limit_up").asInt()).isEqualTo(1);
        assertThat(payload.at("/counts/broken").asInt()).isEqualTo(1);
        assertThat(payload.at("/counts/recovery").asInt()).isEqualTo(1);
        assertThat(payload.at("/counts/limit_down").asInt()).isZero();
        assertThat(payload.at("/counts/new_high").asInt()).isEqualTo(1);
        assertThat(payload.at("/counts/new_low").asInt()).isZero();
        assertThat(payload.at("/counts/volume_surge").asInt()).isEqualTo(1);

        // 行序 = 信号优先级（limit_up > broken > recovery > limit_down > new_high > new_low > volume_surge）
        List<String> firstSignals = new ArrayList<>();
        payload.get("rows").forEach(r -> firstSignals.add(r.get("signals").get(0).asText()));
        assertThat(firstSignals).containsExactly(
                "limit_up", "broken", "recovery", "new_high", "volume_surge");

        // 行形状（AbnormalIntradayRow L870-882 逐键）+ null 保留
        JsonNode broken = payload.get("rows").get(1);
        assertThat(broken.get("symbol").asText()).isEqualTo(BROKEN);
        assertThat(broken.get("signals")).hasSize(1);
        assertThat(broken.get("signals").get(0).asText()).isEqualTo("broken");
        assertThat(broken.get("close").asDouble()).isCloseTo(11.0, within(1e-9));
        assertThat(broken.get("change_pct").asDouble()).isCloseTo(0.10, within(1e-6));
        assertThat(broken.get("amplitude").asDouble()).isCloseTo(0.022, within(1e-6));
        assertThat(broken.get("vol_ratio_5d").isNull()).isTrue();   // 5 bar 无 5 日基线 → null 不补零
        assertThat(broken.get("turnover_rate").asDouble()).isCloseTo(5.0, within(1e-9));
        assertThat(broken.get("consecutive_limit_ups").asInt()).isZero();

        JsonNode locked = payload.get("rows").get(0);
        assertThat(locked.get("consecutive_limit_ups").asInt()).isEqualTo(1);

        JsonNode recovery = payload.get("rows").get(2);
        assertThat(recovery.get("signals").get(0).asText()).isEqualTo("recovery");
        assertThat(recovery.get("change_pct").asDouble()).isCloseTo(-0.01, within(1e-6));

        JsonNode newHigh = payload.get("rows").get(3);
        assertThat(newHigh.get("signals").get(0).asText()).isEqualTo("new_high");

        JsonNode surge = payload.get("rows").get(4);
        assertThat(surge.get("signals").get(0).asText()).isEqualTo("volume_surge");
        assertThat(surge.get("vol_ratio_5d").asDouble()).isCloseTo(2.5, within(1e-9));

        // 平价/纯边缘标的零信号不出行
        List<String> rowSymbols = new ArrayList<>();
        payload.get("rows").forEach(r -> rowSymbols.add(r.get("symbol").asText()));
        assertThat(rowSymbols).doesNotContain(FLAT, TRIG, EDGE);
    }

    @Test
    @Order(6)
    void intradayLimitTruncatesRowsNotCounts() throws Exception {
        JsonNode body = call(alice, "GET", "/api/abnormal/intraday?limit=2", null);
        assertThat(body.at("/body/rows").size()).isEqualTo(2);
        assertThat(body.at("/body/rows/0/signals/0").asText()).isEqualTo("limit_up");
        assertThat(body.at("/body/rows/1/signals/0").asText()).isEqualTo("broken");
        assertThat(body.at("/body/counts/volume_surge").asInt()).isEqualTo(1);   // 计数不被截断
    }
}
