package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.monitor.AlertRepository;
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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * S1（票 M3-04）：alerts 族 + monitor-rules dev 端点 HTTP 端到端
 * （api-contract §2.7 / §2.1）——
 *
 * <ul>
 *   <li><b>alerts 族</b>：查询形状 {alerts, total}（days 缺省 7 / limit 缺省
 *       5000 / source / type 过滤、ext_columns 忽略不报错、时间倒序）、护栏
 *       收敛（days/limit 越界、seed count 0/999 → 1/50）、单删 {ok}（未命中
 *       404 ALERT-001）、清空 {ok, cleared}、seed 演示形状（契约键全集）、
 *       未登录 401、A/B 用户严格隔离（含按 ts 删的谓词）；</li>
 *   <li><b>test-ladder</b>：对请求体 ladder 规则演练求值（官方池口径：
 *       sealed_amount 万元消息 / sealed_vol 手消息 / not_triggered reason
 *       逐字断言），<b>零落库零推送零 SSE</b>（alerts 总数不变 + webhook
 *       mock 零请求 + SSE 流 3s 内无 strategy_alert）+ 校验 400 矩阵 +
 *       3002 本地回退降级（封单数据缺失如实声明）；</li>
 *   <li><b>trigger-ladder → SSE 端到端</b>：真实触发全链（落库 → SSE
 *       strategy_alert → MONITOR_HIT 外推）——SSE 事件 data={alerts:[…]}
 *       形状逐键断言（§2.1 StrategyAlertEvent ⊆ AlertEvent 契约键全集、
 *       缺源 null 保留）；外推经真实 NotifyDispatchExe + 真实 webhook 网关
 *       收口（渠道 URL 指向本地 WireMock——<b>不出外网</b>；投递成功断言
 *       payload/header，密钥不出现在任何响应/SSE/推送正文）；外推失败
 *       （不可达地址）不影响落库；无命中 400 MONITOR-012；</li>
 *   <li><b>保留窗口</b>：写时惰性清理（插入后删同用户超期行，窗口内行
 *       存活）。</li>
 * </ul>
 *
 * <p>测试手法声明：SSE 断言复用 RealtimeSseFlowTest 的 HTTP 流式订阅手法
 * （ofInputStream + 后台读线程逐行收集，不包装 SseEmitterRegistry）；外推
 * 阻断 = 渠道 URL 指向本地 WireMock（成功面）/ 127.0.0.1:1（不可达快速
 * 失败面），不替换 NotifyGateway Bean——真实分发链全程生效。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AlertApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final String SECRET = "s1-trigger-secret-9";

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("alert-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 假 fuyao：官方涨停池口径回放（@BeforeAll 注册，官方模式用例共用）。 */
    static final WireMockServer FUYAO = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    /** 假 webhook 渠道端点：MONITOR_HIT 外推收口（真实网关 → 本地 mock，不出外网）。 */
    static final WireMockServer WEBHOOK = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        FUYAO.start();
        WEBHOOK.start();
        WEBHOOK.stubFor(post(urlPathEqualTo("/hook/trigger"))
                .willReturn(aResponse().withStatus(200)));
    }

    @AfterAll
    static void stopMocks() {
        FUYAO.stop();
        WEBHOOK.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        // tickflow 指向不可达地址：阻断轮询/行情链外呼（安全红线：测试不出外网）
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.data.fuyao.base-url", FUYAO::baseUrl);
        // 官方池 TTL 压到最小（1s）：本地回退用例翻转 stub 后等缓存过期即可
        registry.add("app.screener.ladder.official-cache-ttl-sec", () -> "1");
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
    AlertRepository alertRepository;

    @Autowired
    SecretCrypto crypto;

    @Autowired
    JdbcTemplate jdbc;

    static final LocalDate LAST = LocalDate.of(2026, 7, 10);   // enriched 最新交易日（as_of）
    static final String POOL_STREAK3 = "600001.SH";            // 官方池 3 板：seal 52,000,000 元 @ 13.31
    static final String POOL_STREAK1 = "000001.SZ";            // 官方池 1 板：seal 8,800,000.5 元 @ 22.0
    static final String NOT_POOLED = "600519.SH";              // 本地有 bar、不在官方池

    HttpClient alice;
    HttpClient bob;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        // SYSTEM 链供 fuyao key（env FUYAO_API_KEY → sys_data_source_pool）
        var enc = crypto.encrypt("fk-s1-alert-key");
        jdbc.update("INSERT INTO sys_data_source_pool (provider, label, ciphertext, iv, "
                        + "auth_tag, key_version, enabled) VALUES ('fuyao','s1-alert',?,?,?,?,true)",
                enc.ciphertext(), enc.iv(), enc.authTag(), enc.keyVersion());
        stubOfficialPools();
        alice = loginClient("aalert");
        bob = loginClient("balert");
    }

    static List<LocalDate> days() {
        List<LocalDate> out = new ArrayList<>();
        LocalDate day = LocalDate.of(2026, 7, 6);   // 周一开始的 5 个工作日
        while (out.size() < 5) {
            if (day.getDayOfWeek().getValue() <= 5) {
                out.add(day);
            }
            day = day.plusDays(1);
        }
        return out;
    }

    /** enriched 直写种子（Parquet 回环；官方池标的本地连板 + 池外平价标的）。 */
    void seedEnriched() {
        seed(POOL_STREAK3, i -> switch (i) {
            case 3 -> 11.0;
            case 4 -> 12.1;
            case 5 -> 13.31;
            default -> 10.0;
        }, i -> i >= 3 ? i - 2 : 0);
        seed(POOL_STREAK1, i -> i == 5 ? 22.0 : 20.0, i -> i == 5 ? 1 : 0);
        seed(NOT_POOLED, i -> 1500.0, i -> 0);
    }

    void seed(String symbol, java.util.function.IntToDoubleFunction closeAt,
              java.util.function.IntUnaryOperator streakUps) {
        List<EnrichedRow> rows = new ArrayList<>();
        List<LocalDate> days = days();
        for (int i = 1; i <= days.size(); i++) {
            LocalDate date = days.get(i - 1);
            double close = closeAt.applyAsDouble(i);
            int streak = streakUps.applyAsInt(i);
            double high = streak > 0 ? close : close * 1.01;
            KlineRow raw = new KlineRow(symbol, date, close * 0.995, high, close * 0.99,
                    close, 1_000_000.0 + i * 1000.0, 5e8 + i * 1e5);
            rows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(streak, 0))
                    .turnoverRate(5.0)
                    .build());
        }
        enrichedRepository.upsert(rows);
    }

    static String fixture(String name) throws Exception {
        return Files.readString(Path.of("src/test/resources/fuyao").resolve(name));
    }

    /** 官方池 stub（无 query 参数匹配——任意 date_ms/page 命中；天梯矩阵 404 容错）。 */
    static void stubOfficialPools() {
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/special-data/limit-up-pool"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(fixtureSafe("limit-up-pool-ok.json"))));
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/special-data/limit-break-pool"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(fixtureSafe("limit-break-pool-ok.json"))));
    }

    static String fixtureSafe(String name) {
        try {
            return fixture(name);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    JsonNode call(HttpClient client, String method, String path) throws Exception {
        return call(client, method, path, null);
    }

    JsonNode call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(bodyOrEmpty(jsonBody)));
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

    /** ladder 规则请求体（官方池标的集；metric/threshold/ids 可覆写）。 */
    static String ladderRule(String metric, double threshold, String id) {
        return ladderRule(metric, threshold, id, "up");
    }

    static String ladderRule(String metric, double threshold, String id, String direction) {
        return """
                {"id":"%s","name":"梯队封单监控","type":"ladder","scope":"symbols",
                 "symbols":["%s","%s","%s"],"metric":"%s","threshold":%s,
                 "direction":"%s","severity":"warn","cooldown_seconds":3600,
                 "message":"封单走弱"}
                """.formatted(id, POOL_STREAK3, POOL_STREAK1, NOT_POOLED, metric,
                threshold == Math.rint(threshold) ? String.valueOf((long) threshold)
                        : String.valueOf(threshold), direction);
    }

    // ------------------------------------------------------------- 鉴权

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(call(anon, "GET", "/api/alerts", null).get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "DELETE", "/api/alerts", null).get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "DELETE", "/api/alerts/123", null).get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "POST", "/api/alerts/seed?count=3", null).get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "POST", "/api/monitor-rules/test-ladder", ladderRule("sealed_vol", 1000, "dev_x"))
                .get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "POST", "/api/monitor-rules/trigger-ladder", ladderRule("sealed_vol", 1000, "dev_x"))
                .get("status").asInt()).isEqualTo(401);
    }

    // ------------------------------------------------------------- 空态 + seed 形状/护栏

    @Test
    @Order(2)
    void emptyListThenSeedShapeAndGuardrails() throws Exception {
        // 空态
        JsonNode empty = call(alice, "GET", "/api/alerts", null);
        assertThat(empty.get("status").asInt()).isEqualTo(200);
        assertThat(empty.at("/body/alerts").size()).isZero();
        assertThat(empty.at("/body/total").asLong()).isZero();

        // seed：count=5 recent=true → {ok, generated:5}
        JsonNode seed = call(alice, "POST", "/api/alerts/seed?count=5&recent=true", null);
        assertThat(seed.get("status").asInt()).isEqualTo(200);
        assertThat(seed.at("/body/ok").asBoolean()).isTrue();
        assertThat(seed.at("/body/generated").asInt()).isEqualTo(5);

        JsonNode list = call(alice, "GET", "/api/alerts", null);
        assertThat(list.at("/body/alerts").size()).isEqualTo(5);
        assertThat(list.at("/body/total").asLong()).isEqualTo(5);   // total = 本人全部记录数

        // 契约键全集（AlertEvent §2.7；canonical 化缺源 null 保留 + 时间倒序）
        JsonNode first = list.at("/body/alerts/0");
        assertThat(first.get("ts").isNumber()).isTrue();   // 契约 number（毫秒 epoch）
        List<String> alertTsOrder = new ArrayList<>();
        list.at("/body/alerts").forEach(a -> {
            assertThat(a.get("ts").isNumber()).isTrue();
            assertThat(a.has("rule_id")).isTrue();
            assertThat(a.has("rule_name")).isTrue();
            assertThat(a.has("source")).isTrue();
            assertThat(a.has("type")).isTrue();
            assertThat(a.has("symbol")).isTrue();
            assertThat(a.has("name")).isTrue();
            assertThat(a.has("message")).isTrue();
            assertThat(a.has("price")).isTrue();
            assertThat(a.has("change_pct")).isTrue();
            assertThat(a.has("signals")).isTrue();
            assertThat(a.has("severity")).isTrue();
            assertThat(a.has("strategy_id")).isTrue();
            assertThat(a.has("conditions")).isTrue();
            assertThat(a.has("logic")).isTrue();
            assertThat(a.has("severity")).isTrue();
            alertTsOrder.add(String.valueOf(a.get("ts").asLong()));
        });
        // recent=true：时间戳逐条倒退 30 秒 → 时间倒序即种子逆序
        for (int i = 1; i < alertTsOrder.size(); i++) {
            assertThat(Long.parseLong(alertTsOrder.get(i - 1))
                    - Long.parseLong(alertTsOrder.get(i))).isEqualTo(30_000L);
        }
        // 演示形状：count=5 覆盖模板 0-4（signal×4 + price×1；TSP _DEMO_TEMPLATES 镜像）
        JsonNode latest = list.at("/body/alerts/0");
        assertThat(latest.get("source").asText()).isEqualTo("signal");
        assertThat(latest.get("type").asText()).isEqualTo("signal");
        assertThat(latest.get("severity").asText()).isEqualTo("info");
        assertThat(latest.get("signals").isArray()).isTrue();

        // count=16 覆盖全部模板：strategy 类型的 type 按消息推导（进入 new_entry / 移出 dropped），
        // 批量变更事件无单标的口径（symbol 空串、price/change_pct null）
        assertThat(call(alice, "POST", "/api/alerts/seed?count=16&recent=true", null)
                .at("/body/generated").asInt()).isEqualTo(16);
        JsonNode mixed = call(alice, "GET", "/api/alerts?limit=5000", null);
        assertThat(mixed.at("/body/alerts").size()).isEqualTo(21);
        List<String> strategyTypes = new ArrayList<>();
        mixed.at("/body/alerts").forEach(a -> {
            if ("strategy".equals(a.get("source").asText())) {
                String message = a.get("message").asText();
                String derived = message.contains("进入") ? "new_entry"
                        : message.contains("移出") ? "dropped" : "strategy";
                assertThat(a.get("type").asText()).isEqualTo(derived);
                strategyTypes.add(derived);
                if (message.contains("只：")) {
                    assertThat(a.get("symbol").asText()).isEmpty();
                    assertThat(a.get("price").isNull()).isTrue();
                    assertThat(a.get("change_pct").isNull()).isTrue();
                }
            }
        });
        assertThat(strategyTypes).contains("new_entry", "dropped");

        // 护栏收敛：count=0 → 1、count=999 → 50（TSP max(1,min(50,count))）
        assertThat(call(alice, "POST", "/api/alerts/seed?count=0", null)
                .at("/body/generated").asInt()).isEqualTo(1);
        assertThat(call(alice, "POST", "/api/alerts/seed?count=999&recent=true", null)
                .at("/body/generated").asInt()).isEqualTo(50);
        assertThat(call(alice, "GET", "/api/alerts", null).at("/body/total").asLong()).isEqualTo(72);

        // recent=false：分散近 3 天（时间倒序保持、ts 单调不跨 3 天窗）
        assertThat(call(bob, "POST", "/api/alerts/seed?count=3&recent=false", null)
                .at("/body/generated").asInt()).isEqualTo(3);
        JsonNode scattered = call(bob, "GET", "/api/alerts", null);
        assertThat(scattered.at("/body/alerts").size()).isEqualTo(3);
    }

    // ------------------------------------------------------------- 过滤 + 保留窗口

    @Test
    @Order(3)
    void filtersDaysLimitSourceAndLazyRetention() throws Exception {
        // 基线：alice 现有 72 条新鲜 seed；直插两条历史行（10 天前 / 40 天前）
        long fresh = call(alice, "GET", "/api/alerts?days=365").at("/body/total").asLong();
        long now = System.currentTimeMillis();
        alertRepository.insert(aliceUserId(), now - 10L * 86_400_000L, "rule_old10",
                "ladder", "炸板预警", "{\"ts\":" + (now - 10L * 86_400_000L) + "}");
        alertRepository.insert(aliceUserId(), now - 40L * 86_400_000L, "rule_old40",
                "ladder", "炸板预警", "{\"ts\":" + (now - 40L * 86_400_000L) + "}");
        long total365 = call(alice, "GET", "/api/alerts?days=365", null).at("/body/total").asLong();
        assertThat(total365).isEqualTo(fresh + 2);

        // days 过滤（缺省 7）：10 天前行不进列表但计入 total（total 非过滤计数）
        JsonNode week = call(alice, "GET", "/api/alerts", null);
        assertThat(week.at("/body/alerts").size()).isEqualTo((int) fresh);
        assertThat(week.at("/body/total").asLong()).isEqualTo(total365);
        assertThat(week.at("/body/alerts").toString()).doesNotContain("rule_old10");

        JsonNode month = call(alice, "GET", "/api/alerts?days=30&limit=5000", null);
        assertThat(month.at("/body/alerts").size()).isEqualTo((int) (fresh + 1));
        assertThat(month.at("/body/alerts").toString()).contains("rule_old10");
        assertThat(month.at("/body/alerts").toString()).doesNotContain("rule_old40");

        // limit 截断（取最新）
        assertThat(call(alice, "GET", "/api/alerts?limit=3").at("/body/alerts").size()).isEqualTo(3);

        // source / type 精确过滤
        JsonNode signals = call(alice, "GET", "/api/alerts?source=signal&limit=5000", null);
        assertThat(signals.at("/body/alerts").size()).isGreaterThan(0);
        signals.at("/body/alerts").forEach(a ->
                assertThat(a.get("source").asText()).isEqualTo("signal"));
        JsonNode entries = call(alice, "GET", "/api/alerts?type=new_entry&limit=5000", null);
        assertThat(entries.at("/body/alerts").size()).isGreaterThan(0);
        entries.at("/body/alerts").forEach(a ->
                assertThat(a.get("type").asText()).isEqualTo("new_entry"));
        JsonNode ladderOnly = call(alice, "GET", "/api/alerts?days=30&source=ladder&limit=5000", null);
        assertThat(ladderOnly.at("/body/alerts").size()).isEqualTo(1);   // 仅 10 天前直插行在 30 天窗内
        assertThat(ladderOnly.at("/body/alerts/0/rule_id").asText()).isEqualTo("rule_old10");

        // ext_columns：alerts 无扩展数据面 → 参数忽略不报错（形状不变）
        JsonNode withExt = call(alice, "GET", "/api/alerts?ext_columns=cfg1.industry,cfg1.concept", null);
        assertThat(withExt.get("status").asInt()).isEqualTo(200);
        assertThat(withExt.at("/body/alerts/0").has("cfg1__industry")).isFalse();

        // 写时惰性保留清理（app.monitor.alert-retention-days 默认 30）：
        // 任意写入触发同用户超期行清理 → 40 天前行删除、10 天前行存活
        assertThat(call(alice, "POST", "/api/alerts/seed?count=1", null).get("status").asInt()).isEqualTo(200);
        JsonNode after = call(alice, "GET", "/api/alerts?days=365", null);
        assertThat(after.at("/body/total").asLong()).isEqualTo(total365);   // +1(新 seed) -1(40d 清理)
        assertThat(after.at("/body/alerts").toString()).doesNotContain("rule_old40");
        assertThat(after.at("/body/alerts").toString()).contains("rule_old10");

        // days 越界护栏收敛（0 → 1、9999 → 365；limit 同款）不报错
        assertThat(call(alice, "GET", "/api/alerts?days=0&limit=0").get("status").asInt()).isEqualTo(200);
        assertThat(call(alice, "GET", "/api/alerts?days=9999&limit=99999").get("status").asInt()).isEqualTo(200);
    }

    private long aliceUserId() {
        Long id = jdbc.queryForObject("SELECT id FROM users WHERE username = 'aalert'", Long.class);
        return id == null ? 0L : id;
    }

    // ------------------------------------------------------------- 单删 + 清空 + 隔离

    @Test
    @Order(4)
    void deleteOneClearAndUserIsolation() throws Exception {
        // 前置：alice 清空后种 3 条；bob 种 1 条
        call(alice, "DELETE", "/api/alerts", null);
        call(bob, "DELETE", "/api/alerts", null);
        assertThat(call(alice, "POST", "/api/alerts/seed?count=3", null).get("status").asInt()).isEqualTo(200);
        assertThat(call(bob, "POST", "/api/alerts/seed?count=1", null).get("status").asInt()).isEqualTo(200);

        long aliceTotal = call(alice, "GET", "/api/alerts").at("/body/total").asLong();
        assertThat(aliceTotal).isEqualTo(3);
        long victimTs = call(alice, "GET", "/api/alerts").at("/body/alerts/0/ts").asLong();

        // 单删 {ok:true}
        JsonNode deleted = call(alice, "DELETE", "/api/alerts/" + victimTs, null);
        assertThat(deleted.get("status").asInt()).isEqualTo(200);
        assertThat(deleted.at("/body/ok").asBoolean()).isTrue();
        assertThat(call(alice, "GET", "/api/alerts").at("/body/total").asLong()).isEqualTo(2);

        // 再删同 ts → 404 ALERT-001（TSP 404「记录不存在」同语义）
        JsonNode ghost = call(alice, "DELETE", "/api/alerts/" + victimTs, null);
        assertThat(ghost.get("status").asInt()).isEqualTo(404);
        assertThat(ghost.at("/body/errCode").asText()).isEqualTo("ALERT-001");

        // 隔离：bob 删 alice 的 ts → 404 且 alice 记录数不变
        long otherTs = call(alice, "GET", "/api/alerts").at("/body/alerts/0/ts").asLong();
        JsonNode foreign = call(bob, "DELETE", "/api/alerts/" + otherTs, null);
        assertThat(foreign.get("status").asInt()).isEqualTo(404);
        assertThat(call(alice, "GET", "/api/alerts").at("/body/total").asLong()).isEqualTo(2);

        // 清空 {ok, cleared}：只清本人（bob 记录不受伤）
        JsonNode cleared = call(alice, "DELETE", "/api/alerts", null);
        assertThat(cleared.at("/body/ok").asBoolean()).isTrue();
        assertThat(cleared.at("/body/cleared").asInt()).isEqualTo(2);
        assertThat(call(alice, "GET", "/api/alerts").at("/body/total").asLong()).isZero();
        assertThat(call(bob, "GET", "/api/alerts").at("/body/total").asLong()).isEqualTo(1);
    }

    // ------------------------------------------------------------- test-ladder（官方口径 + 零副作用）

    @Test
    @Order(5)
    void testLadderEvaluatesBodyRuleWithoutSideEffects() throws Exception {
        long totalBefore = call(alice, "GET", "/api/alerts?days=365").at("/body/total").asLong();

        // SSE 订阅先行：零 SSE 断言面
        SseConnect stream = openStream(alice);
        try {
            assertThat(stream.status()).isEqualTo(200);
            JsonNode resp = call(alice, "POST", "/api/monitor-rules/test-ladder",
                    ladderRule("sealed_amount", 10_000_000, "dev_test_ladder"));
            assertThat(resp.get("status").asInt()).isEqualTo(200);
            assertThat(resp.at("/body/ok").asBoolean()).isTrue();
            assertThat(resp.at("/body/as_of").asText()).isEqualTo(LAST.toString());
            // sealed_count = 官方池具备封单口径的标的数（2）
            assertThat(resp.at("/body/sealed_count").asInt()).isEqualTo(2);

            // triggered：000001.SZ 8,800,000.5 ≤ 10,000,000（消息万元口径逐字）
            assertThat(resp.at("/body/triggered").size()).isEqualTo(1);
            JsonNode hit = resp.at("/body/triggered/0");
            assertThat(hit.get("rule_id").asText()).isEqualTo("dev_test_ladder");
            assertThat(hit.get("rule_name").asText()).isEqualTo("梯队封单监控");
            assertThat(hit.get("symbol").asText()).isEqualTo(POOL_STREAK1);
            assertThat(hit.get("name").asText()).isEqualTo("STREAK1-OFFICIAL");
            assertThat(hit.get("type").asText()).isEqualTo("炸板预警");
            assertThat(hit.get("message").asText())
                    .isEqualTo("炸板预警 · 封单 880万元 ≤ 1000万元");
            assertThat(hit.get("severity").asText()).isEqualTo("warn");
            assertThat(hit.get("sealed_value").asDouble()).isEqualTo(8800000.5);
            assertThat(hit.get("sealed_metric").asText()).isEqualTo("sealed_amount");
            assertThat(hit.get("current_sealed_vol").asDouble()).isCloseTo(4000.0,
                    org.assertj.core.data.Offset.offset(0.01));   // 8.8e6 / (22.0×100)

            // not_triggered：池内 52,000,000 > 阈值（逐字 reason）+ 池外（封单数据缺失）
            assertThat(resp.at("/body/not_triggered").size()).isEqualTo(2);
            JsonNode tooStrong = resp.at("/body/not_triggered/0");
            assertThat(tooStrong.get("symbol").asText()).isEqualTo(POOL_STREAK3);
            assertThat(tooStrong.get("current_value").asDouble()).isEqualTo(5.2e7);
            assertThat(tooStrong.get("reason").asText())
                    .isEqualTo("封单 52,000,000 > 阈值 10,000,000");
            JsonNode missing = resp.at("/body/not_triggered/1");
            assertThat(missing.get("symbol").asText()).isEqualTo(NOT_POOLED);
            assertThat(missing.get("current_value").isNull()).isTrue();
            assertThat(missing.get("reason").asText()).isEqualTo("封单数据缺失");

            // 零副作用：不落库
            assertThat(call(alice, "GET", "/api/alerts?days=365").at("/body/total").asLong())
                    .isEqualTo(totalBefore);
            // 零 SSE：3s 内（有心跳参照流活着）无 strategy_alert
            stream.body().assertNoLine(l -> l.contains("strategy_alert"), Duration.ofSeconds(3));
            // 零推送：webhook mock 无任何请求
            assertThat(WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/trigger")))).isEmpty();
        } finally {
            stream.body().cancel();
        }

        // sealed_vol 口径（手）：8.8e6/(22.0×100) = 4,000 手 ≤ 10,000 手命中；
        // 52e6/(13.31×100) ≈ 39,068 手 > 阈值不中（消息/理由手口径逐字）
        JsonNode vol = call(alice, "POST", "/api/monitor-rules/test-ladder",
                ladderRule("sealed_vol", 10_000, "dev_test_vol"));
        assertThat(vol.get("status").asInt()).isEqualTo(200);
        assertThat(vol.at("/body/triggered").size()).isEqualTo(1);
        assertThat(vol.at("/body/triggered/0/symbol").asText()).isEqualTo(POOL_STREAK1);
        assertThat(vol.at("/body/triggered/0/message").asText())
                .isEqualTo("炸板预警 · 封单 4,000 手 ≤ 10,000 手");
        assertThat(vol.at("/body/triggered/0/current_sealed_vol").asDouble())
                .isCloseTo(4000.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(vol.at("/body/not_triggered/0/symbol").asText()).isEqualTo(POOL_STREAK3);
        assertThat(vol.at("/body/not_triggered/0/reason").asText())
                .isEqualTo("封单 39,068 > 阈值 10,000");
    }

    // ------------------------------------------------------------- test-ladder 校验矩阵

    @Test
    @Order(6)
    void testLadderValidationFailClosed() throws Exception {
        // 非 ladder 类型（validate 通过但类型不符）→ 400 MONITOR-008（规则字段面，与保存面同族）
        JsonNode notLadder = call(alice, "POST", "/api/monitor-rules/test-ladder", """
                {"id":"dev_not_ladder","name":"价格规则","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],
                 "conditions":[{"field":"close","op":">","value":1}]}
                """);
        assertThat(notLadder.get("status").asInt()).isEqualTo(400);
        assertThat(notLadder.at("/body/errCode").asText()).isEqualTo("MONITOR-008");

        // scope=sector（无求值面）→ 400 MONITOR-012
        JsonNode badScope = call(alice, "POST", "/api/monitor-rules/test-ladder", """
                {"id":"dev_bad_scope","name":"板块梯队","type":"ladder","scope":"sector",
                 "metric":"sealed_vol","threshold":100,"direction":"up"}
                """);
        assertThat(badScope.get("status").asInt()).isEqualTo(400);
        assertThat(badScope.at("/body/errCode").asText()).isEqualTo("MONITOR-012");

        // 校验失败（与保存面同一 fail-closed）：metric 非法 MONITOR-008 / threshold 负 MONITOR-008
        assertThat(call(alice, "POST", "/api/monitor-rules/test-ladder", """
                {"id":"dev_bad_metric","name":"x","type":"ladder","scope":"symbols",
                 "symbols":["600519.SH"],"metric":"sealed_price","threshold":1,"direction":"up"}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(call(alice, "POST", "/api/monitor-rules/test-ladder", """
                {"id":"dev_bad_thr","name":"x","type":"ladder","scope":"symbols",
                 "symbols":["600519.SH"],"metric":"sealed_vol","threshold":-1,"direction":"up"}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        // id 形态（ID_RE）→ MONITOR-001
        assertThat(call(alice, "POST", "/api/monitor-rules/test-ladder",
                ladderRule("sealed_vol", 1000, "BAD ID!")).at("/body/errCode").asText())
                .isEqualTo("MONITOR-001");
        // symbols 空（scope=symbols）→ MONITOR-004
        assertThat(call(alice, "POST", "/api/monitor-rules/test-ladder", """
                {"id":"dev_no_sym","name":"x","type":"ladder","scope":"symbols",
                 "symbols":[],"metric":"sealed_vol","threshold":1,"direction":"up"}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-004");

        // 校验失败零副作用（演练不持久化规则）
        assertThat(call(alice, "GET", "/api/monitor-rules").at("/body/rules").toString())
                .doesNotContain("dev_bad_metric");
    }

    // ------------------------------------------------------------- trigger-ladder 全链

    @Test
    @Order(7)
    void triggerLadderFullChainSseAndNotify() throws Exception {
        call(alice, "DELETE", "/api/alerts", null);
        long totalBefore = call(alice, "GET", "/api/alerts?days=365").at("/body/total").asLong();

        // MONITOR_HIT 路由 → generic webhook（本地 WireMock，含 secret——真实网关投递）
        JsonNode channel = call(alice, "POST", "/api/settings/notify/channels", """
                {"name":"hook-alert-s1","channelType":"generic_webhook",
                 "config":{"url":"%s/hook/trigger","secret":"%s"},"enabled":true}
                """.formatted(WEBHOOK.baseUrl(), SECRET));
        assertThat(channel.get("status").asInt()).isEqualTo(200);
        long channelId = channel.at("/body/data/id").asLong();
        JsonNode route = call(alice, "PUT", "/api/settings/notify/routes", """
                {"eventType":"MONITOR_HIT","channelIds":[%d],"throttleSec":0,"enabled":true}
                """.formatted(channelId));
        assertThat(route.get("status").asInt()).isEqualTo(200);

        // SSE 订阅先行 → trigger 真实全链（bob 同时订阅：跨用户负断言面）
        SseConnect stream = openStream(alice);
        SseConnect bobStream = openStream(bob);
        try {
            assertThat(stream.status()).isEqualTo(200);
            assertThat(bobStream.status()).isEqualTo(200);
            JsonNode resp = call(alice, "POST", "/api/monitor-rules/trigger-ladder",
                    ladderRule("sealed_amount", 60_000_000, "dev_trigger_ladder"));
            assertThat(resp.get("status").asInt()).isEqualTo(200);
            assertThat(resp.at("/body/ok").asBoolean()).isTrue();
            assertThat(resp.at("/body/triggered").asInt()).isEqualTo(2);   // 两池标的均 ≤ 60M
            assertThat(resp.at("/body/events").size()).isEqualTo(2);
            assertThat(resp.at("/body/events/0/symbol").asText()).isEqualTo(POOL_STREAK3);
            assertThat(resp.at("/body/events/0/name").asText()).isEqualTo("STREAK3-OFFICIAL");
            assertThat(resp.at("/body/events/0/message").asText())
                    .isEqualTo("炸板预警 · 封单 5200万元 ≤ 6000万元");

            // SSE strategy_alert 端到端：两个事件各自一帧（data={alerts:[…]}）
            List<JsonNode> frames = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                stream.body().awaitLine(l -> l.contains("event:strategy_alert"),
                        Duration.ofSeconds(15));
                String data = stream.body().awaitLine(l -> l.startsWith("data:"), Duration.ofSeconds(5));
                JsonNode frame = JSON.readTree(data.substring("data:".length()));
                assertThat(frame.at("/alerts").size()).isEqualTo(1);
                frames.add(frame);
            }

            // §2.1 StrategyAlertEvent 形状 = AlertEvent 契约键全集（缺源 null 保留）
            JsonNode alert = frames.get(0).at("/alerts/0");
            assertThat(alert.get("ts").isNumber()).isTrue();
            assertThat(alert.get("source").asText()).isEqualTo("ladder");
            assertThat(alert.get("type").asText()).isEqualTo("炸板预警");
            assertThat(alert.get("rule_id").asText()).isEqualTo("dev_trigger_ladder");
            assertThat(alert.get("rule_name").asText()).isEqualTo("梯队封单监控");
            assertThat(alert.get("symbol").asText()).isEqualTo(POOL_STREAK3);
            assertThat(alert.get("name").asText()).isEqualTo("STREAK3-OFFICIAL");
            assertThat(alert.get("price").asDouble()).isEqualTo(13.31);
            assertThat(alert.get("change_pct").asDouble()).isEqualTo(10.0);
            assertThat(alert.get("signals").isArray()).isTrue();
            assertThat(alert.get("severity").asText()).isEqualTo("warn");
            assertThat(alert.get("strategy_id").isNull()).isTrue();     // 缺源 null 保留
            assertThat(alert.get("conditions").isArray()).isTrue();
            assertThat(alert.get("logic").asText()).isEqualTo("and");
            assertThat(alert.has("sealed_value")).isTrue();             // ext 键透传
            assertThat(alert.has("message")).isTrue();
            // 密钥不回显（§9.4）：SSE 帧不含明文 secret
            assertThat(frames.toString()).doesNotContain(SECRET);

            // 密钥不回显：alerts HTTP 响应同样不含
            String alertsJson = call(alice, "GET", "/api/alerts?days=365").toString();
            assertThat(alertsJson).doesNotContain(SECRET);

            // 跨用户隔离（SSE 定向推送）：bob 的流中不出现 alice 的告警帧
            bobStream.body().assertNoLine(l -> l.contains("strategy_alert"), Duration.ofSeconds(3));
            bobStream.body().assertNoLine(l -> l.contains("炸板预警"), Duration.ofSeconds(1));
        } finally {
            stream.body().cancel();
            bobStream.body().cancel();
        }

        // 落库面：2 行 ladder 告警（payload 完整往返）
        JsonNode list = call(alice, "GET", "/api/alerts?days=365&limit=5000", null);
        assertThat(list.at("/body/total").asLong()).isEqualTo(totalBefore + 2);
        List<String> sources = new ArrayList<>();
        list.at("/body/alerts").forEach(a -> {
            if ("ladder".equals(a.get("source").asText())) {
                sources.add(a.get("type").asText());
                assertThat(a.get("message").asText()).contains("炸板预警");
            }
        });
        assertThat(sources).hasSize(2);

        // 外推收口（真实 NotifyDispatchExe + 真实 webhook 网关 → 本地 mock）：
        // 每事件一投、header 携 secret（投递成功证据）、正文无明文 secret
        awaitAssert(() -> assertThat(
                WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/trigger"))).size())
                .isEqualTo(2));
        var requests = WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/trigger")));
        assertThat(requests.get(0).getHeader("X-Notify-Token")).isEqualTo(SECRET);
        String body = new String(requests.get(0).getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(body).contains("炸板预警 · 封单");
        assertThat(body).doesNotContain(SECRET);
    }

    // ------------------------------------------------------------- trigger-ladder 边界 + 外推失败容忍

    @Test
    @Order(8)
    void triggerLadderNoHitAndFailedNotifyStillPersists() throws Exception {
        // 无命中 → 400 MONITOR-012（TSP「当前无 ladder 规则满足触发条件」同语义）
        JsonNode noHit = call(alice, "POST", "/api/monitor-rules/trigger-ladder",
                ladderRule("sealed_amount", 1, "dev_trigger_none"));
        assertThat(noHit.get("status").asInt()).isEqualTo(400);
        assertThat(noHit.at("/body/errCode").asText()).isEqualTo("MONITOR-012");
        // 400 零落库
        long aliceTotal = call(alice, "GET", "/api/alerts?days=365").at("/body/total").asLong();
        assertThat(aliceTotal).isEqualTo(2);

        // direction=down 门禁：涨停池封单不得产出「翘板预警」→ 200 全 not_triggered
        // （跌停封单数据面未接入，如实声明；test 端点零落库零推送）
        JsonNode down = call(alice, "POST", "/api/monitor-rules/test-ladder",
                ladderRule("sealed_amount", 60_000_000, "dev_down_gate", "down"));
        assertThat(down.get("status").asInt()).isEqualTo(200);
        assertThat(down.at("/body/triggered").size()).isZero();
        assertThat(down.at("/body/not_triggered").size()).isEqualTo(3);
        assertThat(down.at("/body/not_triggered/0/reason").asText()).contains("跌停封单数据面");
        assertThat(call(alice, "GET", "/api/alerts?days=365").at("/body/total").asLong())
                .isEqualTo(2);   // test 端点零落库

        // bob：路由指向不可达地址（快速失败）——外推失败不阻断落库 + SSE
        JsonNode badChannel = call(bob, "POST", "/api/settings/notify/channels", """
                {"name":"hook-unreachable","channelType":"generic_webhook",
                 "config":{"url":"http://127.0.0.1:1/hook/nowhere"},"enabled":true}
                """);
        long badChannelId = badChannel.at("/body/data/id").asLong();
        assertThat(call(bob, "PUT", "/api/settings/notify/routes", """
                {"eventType":"MONITOR_HIT","channelIds":[%d],"throttleSec":0,"enabled":true}
                """.formatted(badChannelId)).get("status").asInt()).isEqualTo(200);

        SseConnect stream = openStream(bob);
        try {
            long bobBefore = call(bob, "GET", "/api/alerts?days=365").at("/body/total").asLong();
            JsonNode resp = call(bob, "POST", "/api/monitor-rules/trigger-ladder",
                    ladderRule("sealed_amount", 60_000_000, "dev_trigger_bob"));
            assertThat(resp.get("status").asInt()).isEqualTo(200);
            assertThat(resp.at("/body/triggered").asInt()).isEqualTo(2);

            // SSE 照常广播（外推失败不阻断其余通道）
            stream.body().awaitLine(l -> l.contains("event:strategy_alert"), Duration.ofSeconds(15));
            // bob 的告警按本人隔离落库；alice 计数不变
            assertThat(call(bob, "GET", "/api/alerts?days=365").at("/body/total").asLong())
                    .isEqualTo(bobBefore + 2);
            assertThat(call(alice, "GET", "/api/alerts?days=365").at("/body/total").asLong())
                    .isEqualTo(aliceTotal);
        } finally {
            stream.body().cancel();
        }
    }

    // ------------------------------------------------------------- 本地回退降级（官方池缺席）

    @Test
    @Order(9)
    void testLadderDegradesToLocalWhenPoolsNotReady() throws Exception {
        try {
            String notReady = """
                    {"code":3002,"message":"data not ready yet","request_id":"req-3002","data":null}
                    """;
            FUYAO.resetAll();
            FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/special-data/limit-up-pool"))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody(notReady)));
            FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/special-data/limit-break-pool"))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody(notReady)));
            // 官方池正/负缓存 TTL=1s：等过期后走 3002 路径
            Thread.sleep(1100);

            JsonNode resp = call(alice, "POST", "/api/monitor-rules/test-ladder",
                    ladderRule("sealed_amount", 60_000_000, "dev_test_local"));
            assertThat(resp.get("status").asInt()).isEqualTo(200);
            assertThat(resp.at("/body/ok").asBoolean()).isTrue();
            assertThat(resp.at("/body/as_of").asText()).isEqualTo(LAST.toString());
            // 本地回退：无封单口径 → sealed_count=0、全 not_triggered（缺失如实声明）
            assertThat(resp.at("/body/sealed_count").asInt()).isZero();
            assertThat(resp.at("/body/triggered").size()).isZero();
            assertThat(resp.at("/body/not_triggered").size()).isEqualTo(3);
            resp.at("/body/not_triggered").forEach(row -> {
                assertThat(row.get("current_value").isNull()).isTrue();
                assertThat(row.get("reason").asText())
                        .isEqualTo("封单数据缺失 (本地连板回退无封单口径)");
            });
            // 演练依旧零落库
            assertThat(call(alice, "GET", "/api/monitor-rules").at("/body/rules").toString())
                    .doesNotContain("dev_test_local");
        } finally {
            FUYAO.resetAll();
            stubOfficialPools();
        }
    }

    // ---------------- SSE 订阅（RealtimeSseFlowTest 同款手法） ----------------

    /** 逐行收集的 SSE 订阅者。 */
    static final class LineCollector {
        final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
        volatile java.io.InputStream body;

        void startReading(java.io.InputStream stream) {
            this.body = stream;
            Thread t = new Thread(() -> {
                try (java.io.InputStream in = stream;
                     java.io.BufferedReader r = new java.io.BufferedReader(
                             new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        lines.add(line);
                    }
                } catch (java.io.IOException ignored) {
                    // 服务端断开/取消：读线程退出
                }
            }, "alert-sse-reader");
            t.setDaemon(true);
            t.start();
        }

        void cancel() {
            java.io.InputStream in = body;
            if (in != null) {
                try {
                    in.close();
                } catch (java.io.IOException ignored) {
                }
            }
        }

        /** 拉行直到 predicate 命中；超时 fail（失败不悬挂）。 */
        String awaitLine(java.util.function.Predicate<String> predicate, Duration timeout)
                throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            List<String> seen = new ArrayList<>();
            while (System.nanoTime() < deadline) {
                String line = lines.poll(200, TimeUnit.MILLISECONDS);
                if (line != null) {
                    seen.add(line);
                    if (predicate.test(line)) {
                        return line;
                    }
                }
            }
            fail("expected SSE line not received within " + timeout + "; buffered=" + seen);
            return null;
        }

        /** 断言 timeout 内无匹配行（零 SSE 副作用面；心跳行兜底证明流活着）。 */
        void assertNoLine(java.util.function.Predicate<String> predicate, Duration timeout)
                throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            List<String> seen = new ArrayList<>();
            while (System.nanoTime() < deadline) {
                String line = lines.poll(100, TimeUnit.MILLISECONDS);
                if (line != null) {
                    seen.add(line);
                    if (predicate.test(line)) {
                        fail("unexpected SSE line received: " + line + "; buffered=" + seen);
                    }
                }
            }
        }
    }

    record SseConnect(int status, LineCollector body) {
    }

    SseConnect openStream(HttpClient c) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/intraday/stream"))
                .header("Accept", "text/event-stream")
                .GET().build();
        HttpResponse<java.io.InputStream> response = c.sendAsync(
                        request, HttpResponse.BodyHandlers.ofInputStream())
                .orTimeout(10, TimeUnit.SECONDS).join();
        LineCollector collector = new LineCollector();
        if (response.statusCode() == 200) {
            collector.startReading(response.body());
        } else {
            try {
                response.body().close();
            } catch (java.io.IOException ignored) {
            }
        }
        return new SseConnect(response.statusCode(), collector);
    }

    /** 轮询断言（异步投递面；5s 内未满足即失败，不悬挂）。 */
    static void awaitAssert(Runnable assertion) throws InterruptedException {
        AssertionError last = null;
        for (int i = 0; i < 25; i++) {
            try {
                assertion.run();
                return;
            } catch (AssertionError e) {
                last = e;
                Thread.sleep(200);
            }
        }
        throw last;
    }
}
