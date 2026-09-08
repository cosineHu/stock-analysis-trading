package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * S1（票 M3-05）：评估引擎驱动的触发端到端——fixture enriched + 直接种
 * SnapshotCache 驱动 {@code MonitorEngineExe.onQuoteTick()} 一轮评估：
 *
 * <ul>
 *   <li><b>price 全链</b>：快照价覆盖（close←last_price、change_pct←pct/100）
 *       命中 → alerts 落库 + SSE strategy_alert（形状=§2.1 契约键）+
 *       MONITOR_HIT 外推（本地 WireMock webhook 收口）；direction 门
 *       up/down 两态；</li>
 *   <li><b>cooldown</b>：二轮同规则×标的不重复；</li>
 *   <li><b>signal</b>：op=truth 条件恒不满足（纯 truth 规则零误报；truth+阈值
 *       or 规则仍可由阈值侧触发）；</li>
 *   <li><b>strategy</b>：ScreenerRunExe 同路径命中——首轮基线不触发、次轮
 *       buy_signal/pool_entry diff 命中、fixture 翻转后 pool_exit 命中
 *       （direction=exit 门放行出场侧）；</li>
 *   <li><b>date</b>：到期日触发一次（今日到期措辞）、盘后管道回调触发
 *       lead_days 窗口内规则（N天后到期措辞）；</li>
 *   <li><b>watchlist_group</b>：空组=空集（零告警）、有组成员命中；</li>
 *   <li><b>竞价落定专项轮</b>：窗口内 3002 → 跳过留痕（status 可查）；
 *       竞价就绪 → 竞价价覆盖命中（price=1666 auction 价）；</li>
 *   <li><b>多用户</b>：bob 规则独立命中并按 username 定向 SSE（隔离）；
 *   <li><b>票06 四类型</b>（Order 7–11）：volume_delta 快照差分窗口（冷启动首轮
 *       跳过 → 次轮差分命中 → cooldown 去重）；ladder 官方口径（池 fixture 命中
 *       + boards 透传）与竞价落定轮（触板 × auction_unmatched 封单口径）；market
 *       产物缺失跳过留痕 → 产物落盘命中；abnormal 边缘触发（首轮观测不触发 →
 *       穿阈触发 → 持续超阈不重复）；ladder 在官方池缺失时本地回退零事件
 *       （Order 1 断言）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MonitorEngineFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String SECRET = "s1-engine-secret-7";

    static final LocalDate LAST = LocalDate.of(2026, 7, 10);   // enriched 最新交易日（as_of）
    static final String STREAK = "600001.SH";                  // 连板 3（策略/竞价标的）
    static final String NEW_STREAK = "600003.SH";              // 次轮新入池连板（diff 触发面）
    static final String FLAT = "000001.SZ";                    // 平价标的（快照价 19）
    static final String MOUTAI = "600519.SH";                  // 高价标的（快照价 1600/-5%）

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("engine-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 可拨钟（竞价窗口 09:15–09:30 + date 窗口语义确定性；区切换保持上海语义）。 */
    static final AtomicReference<Instant> NOW = new AtomicReference<>(
            Instant.parse("2026-07-10T01:20:00Z"));   // 北京 2026-07-10（周五）09:20

    @TestConfiguration
    static class MutableClockConfig {

        @Bean
        @Primary
        Clock testClock() {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneId.of("Asia/Shanghai");
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;   // 测试桩：区切换不改变瞬时值语义
                }

                @Override
                public Instant instant() {
                    return NOW.get();
                }
            };
        }
    }

    /** 假 fuyao：竞价快照回放（默认 3002 未就绪 → 竞价轮跳过路径）。 */
    static final WireMockServer FUYAO = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    /** 假 webhook 渠道端点：MONITOR_HIT 外推收口（真实网关 → 本地 mock，不出外网）。 */
    static final WireMockServer WEBHOOK = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        FUYAO.start();
        WEBHOOK.start();
        WEBHOOK.stubFor(post(urlPathEqualTo("/hook/engine"))
                .willReturn(aResponse().withStatus(200)));
        stubAuctionNotReady();
    }

    static final String ERROR_3002 =
            "{\"code\":3002,\"message\":\"data not ready yet\",\"request_id\":\"r\",\"data\":null}";

    static void stubAuctionNotReady() {
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/auction/snapshot"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(ERROR_3002)));
    }

    static void stubAuctionReady() {
        FUYAO.resetAll();
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/auction/snapshot"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r","data":{
                                  "timestamp":1783190400000,"auction_phase":"final","data_status":"ready","total":1,
                                  "item":[{"thscode":"600519.SH","ticker":"600519","name":"贵州茅台",
                                           "auction_price":1666.0,"auction_pct":4.1,"auction_volume":100.0,
                                           "auction_amount":166600.0,"auction_unmatched":null,
                                           "pre_close_price":1600.0,"open_price":1666.0,"last_price":null,
                                           "float_market_cap":null}]}}
                                """)));
    }

    @AfterAll
    static void stopMocks() {
        FUYAO.stop();
        WEBHOOK.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "true");   // 引擎总门（本票被测态）
        registry.add("app.pipeline.check-interval-sec", () -> "3600");   // 管道调度不打扰测试
        // 测试时钟固定北京 09:20（pre-market 窗口内）——pre-market 起点推到时钟之后，
        // 防 PipelineScheduler 启动检查真实跑一轮盘前管道（对黑洞 tickflow 产生噪声）
        registry.add("app.pipeline.pre-market-start", () -> "09:25");
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");   // 轮询不出网
        registry.add("app.data.fuyao.base-url", FUYAO::baseUrl);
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
    com.cosine.stock.app.monitor.MonitorEngineExe engine;

    @Autowired
    com.cosine.stock.app.realtime.executor.SnapshotCache snapshotCache;

    @Autowired
    ParquetEnrichedRepository enrichedRepository;

    @Autowired
    com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository
            marketIndicatorRepository;

    @Autowired
    SecretCrypto crypto;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    UserRepository userRepository;

    @Autowired
    WatchlistRepository watchlistRepository;

    long aliceId;
    long bobId;
    long filledGroupId;
    long emptyGroupId;

    HttpClient alice;
    HttpClient bob;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        // SYSTEM 链供 fuyao key（env FUYAO_API_KEY → sys_data_source_pool）
        var enc = crypto.encrypt("fk-s1-engine-key");
        jdbc.update("INSERT INTO sys_data_source_pool (provider, label, ciphertext, iv, "
                        + "auth_tag, key_version, enabled) VALUES ('fuyao','s1-engine',?,?,?,?,true)",
                enc.ciphertext(), enc.iv(), enc.authTag(), enc.keyVersion());

        alice = loginClient("engalice");
        bob = loginClient("engbob");
        aliceId = userId("engalice");
        bobId = userId("engbob");

        // watchlist 分组：有组（含 000001.SZ）+ 空组（scope 解析两态）
        filledGroupId = watchlistRepository.insertGroup(aliceId, "引擎组", "teal");
        emptyGroupId = watchlistRepository.insertGroup(aliceId, "空组", "sky");
        long watchlistId = watchlistRepository.watchlistId(aliceId);
        watchlistRepository.insertItem(watchlistId, aliceId, FLAT, "", 0,
                List.of(filledGroupId));

        // webhook 路由（alice）：MONITOR_HIT → 本地 mock（外推收口）
        JsonNode channel = call(alice, "POST", "/api/settings/notify/channels", """
                {"name":"hook-engine","channelType":"generic_webhook",
                 "config":{"url":"%s/hook/engine","secret":"%s"},"enabled":true}
                """.formatted(WEBHOOK.baseUrl(), SECRET));
        long channelId = channel.at("/body/data/id").asLong();
        assertThat(call(alice, "PUT", "/api/settings/notify/routes", """
                {"eventType":"MONITOR_HIT","channelIds":[%d],"throttleSec":0,"enabled":true}
                """.formatted(channelId)).get("status").asInt()).isEqualTo(200);

        // 行情快照（盘中覆盖源）：600519 -5%、000001 -5%、600001 +10%
        snapshotCache.replaceAll(List.of(
                new com.cosine.stock.domain.market.SnapshotQuote(
                        MOUTAI, "贵州茅台", 1600.0, 1684.21, null, null, null, null, null,
                        -5.0, NOW.get().toEpochMilli()),
                new com.cosine.stock.domain.market.SnapshotQuote(
                        FLAT, "平安银行", 19.0, 20.0, null, null, null, null, null,
                        -5.0, NOW.get().toEpochMilli()),
                new com.cosine.stock.domain.market.SnapshotQuote(
                        STREAK, "连板序列股", 13.31, 12.1, null, null, null, null, null,
                        10.0, NOW.get().toEpochMilli())));

        // alice 规则集（id 升序 = 引擎评估序）
        createRule(alice, """
                {"id":"eng_date_reminder","name":"批次到期","type":"date","scope":"symbols",
                 "symbols":["600519.SH"],"remind_date":"2026-07-10","lead_days":0,
                 "message":"批次到期提醒"}
                """);
        createRule(alice, """
                {"id":"eng_group_empty","name":"空组监控","type":"price","scope":"watchlist_group",
                 "group_id":"%s","conditions":[{"field":"close","op":">","value":0}]}
                """.formatted(emptyGroupId));
        createRule(alice, """
                {"id":"eng_group_has","name":"分组监控","type":"price","scope":"watchlist_group",
                 "group_id":"%s","conditions":[{"field":"close","op":"<","value":100}]}
                """.formatted(filledGroupId));
        createRule(alice, """
                {"id":"eng_price_down_gate","name":"向下跌破","type":"price","scope":"symbols",
                 "symbols":["000001.SZ"],"conditions":[{"field":"close","op":">","value":1}],
                 "direction":"down"}
                """);
        createRule(alice, """
                {"id":"eng_price_drop","name":"茅台跌幅监控","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"change_pct","op":"<","value":-0.03}],
                 "logic":"or","severity":"warn"}
                """);
        createRule(alice, """
                {"id":"eng_price_up_gate","name":"向上突破","type":"price","scope":"symbols",
                 "symbols":["000001.SZ"],"conditions":[{"field":"close","op":">","value":1}],
                 "direction":"up"}
                """);
        createRule(alice, """
                {"id":"eng_signal_truth_only","name":"纯信号","type":"signal","scope":"symbols",
                 "symbols":["600519.SH"],
                 "conditions":[{"field":"signal_volume_surge","op":"truth"}],"logic":"and"}
                """);
        createRule(alice, """
                {"id":"eng_signal_truth_or","name":"信号或阈值","type":"signal","scope":"symbols",
                 "symbols":["600519.SH"],
                 "conditions":[{"field":"signal_volume_surge","op":"truth"},
                               {"field":"change_pct","op":"<","value":-0.03}],"logic":"or"}
                """);
        createRule(alice, """
                {"id":"eng_skip_ladder","name":"梯队封单","type":"ladder","scope":"symbols",
                 "symbols":["600001.SH"],"metric":"sealed_amount","threshold":10000000,
                 "direction":"up"}
                """);
        createRule(alice, """
                {"id":"eng_strategy_exit_gate","name":"策略出场","type":"strategy","scope":"all",
                 "strategy_id":"consecutive_limit_ups","direction":"exit",
                 "notify_events":["sell_signal","pool_exit"]}
                """);
        createRule(alice, """
                {"id":"eng_strategy_streak","name":"策略连板","type":"strategy","scope":"all",
                 "strategy_id":"consecutive_limit_ups","direction":"entry",
                 "notify_events":["buy_signal","pool_entry"]}
                """);
        // bob：跨用户隔离面（同轮独立命中 + SSE 定向）
        createRule(bob, """
                {"id":"bob_price_rule","name":"bob 高价","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1500}]}
                """);
    }

    void seedEnriched() {
        seed(STREAK, i -> switch (i) {
            case 3 -> 11.0;
            case 4 -> 12.1;
            case 5 -> 13.31;
            default -> 10.0;
        }, i -> i >= 3 ? i - 2 : 0);
        seed(FLAT, i -> 20.0, i -> 0);
        seed(MOUTAI, i -> 1500.0, i -> 0);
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

    long userId(String username) {
        UserEntity user = userRepository.findByUsername(username).orElseThrow();
        return user.getId();
    }

    void createRule(HttpClient client, String body) throws Exception {
        JsonNode resp = call(client, "POST", "/api/monitor-rules", body);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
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

    JsonNode alertsOf(HttpClient client) throws Exception {
        return call(client, "GET", "/api/alerts?days=365&limit=5000", null);
    }

    List<JsonNode> alertsByRule(JsonNode list, String ruleId) {
        List<JsonNode> out = new ArrayList<>();
        list.at("/body/alerts").forEach(a -> {
            if (ruleId.equals(a.path("rule_id").asText())) {
                out.add(a);
            }
        });
        return out;
    }

    // ---------------- SSE 订阅（AlertApiFlowTest 同款手法） ----------------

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
            }, "engine-sse-reader");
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

    // ================================================================ 用例

    @Test
    @Order(1)
    void firstTickFiresFullChainSseNotifyAndIsolation() throws Exception {
        SseConnect aliceStream = openStream(alice);
        SseConnect bobStream = openStream(bob);
        try {
            assertThat(aliceStream.status()).isEqualTo(200);
            assertThat(bobStream.status()).isEqualTo(200);

            engine.onQuoteTick();   // 引擎一轮（盘前 09:20：竞价窗口内，3002 → 竞价轮跳过）

            // alice 5 帧：date_reminder + group_has + price_down_gate + price_drop + signal_truth_or
            List<JsonNode> aliceFrames = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                aliceStream.body().awaitLine(l -> l.contains("event:strategy_alert"),
                        Duration.ofSeconds(15));
                String data = aliceStream.body().awaitLine(l -> l.startsWith("data:"),
                        Duration.ofSeconds(5));
                aliceFrames.add(JSON.readTree(data.substring("data:".length())).at("/alerts/0"));
            }
            List<String> ruleIds = new ArrayList<>();
            aliceFrames.forEach(f -> ruleIds.add(f.path("rule_id").asText()));
            assertThat(ruleIds).containsExactlyInAnyOrder(
                    "eng_date_reminder", "eng_group_has", "eng_price_down_gate",
                    "eng_price_drop", "eng_signal_truth_or");

            // price 快照价覆盖证据：price=1600（快照价，非 enriched 1500）、change_pct=-0.05（-5%/100）
            JsonNode drop = aliceFrames.stream()
                    .filter(f -> "eng_price_drop".equals(f.path("rule_id").asText()))
                    .findFirst().orElseThrow();
            assertThat(drop.path("source").asText()).isEqualTo("price");
            assertThat(drop.path("type").asText()).isEqualTo("price");
            assertThat(drop.path("symbol").asText()).isEqualTo(MOUTAI);
            assertThat(drop.path("name").asText()).isEqualTo("贵州茅台");
            assertThat(drop.path("price").asDouble()).isEqualTo(1600.0);
            assertThat(drop.path("change_pct").asDouble()).isEqualTo(-0.05);
            assertThat(drop.path("severity").asText()).isEqualTo("warn");
            assertThat(drop.path("strategy_id").isNull()).isTrue();
            assertThat(drop.path("message").asText()).contains("现价 1600").contains("-5.0%");
            assertThat(drop.path("conditions").isArray()).isTrue();
            assertThat(drop.path("logic").asText()).isEqualTo("or");

            // date 措辞（TSP date_rule 镜像）：今日到期、单标的 symbol 携带
            JsonNode date = aliceFrames.stream()
                    .filter(f -> "eng_date_reminder".equals(f.path("rule_id").asText()))
                    .findFirst().orElseThrow();
            assertThat(date.path("source").asText()).isEqualTo("date");
            assertThat(date.path("type").asText()).isEqualTo("date_reminder");
            assertThat(date.path("symbol").asText()).isEqualTo(MOUTAI);
            assertThat(date.path("message").asText()).contains("今日到期");
            assertThat(date.path("price").isNull()).isTrue();

            // direction 门：up 被当日下跌封阻（eng_price_up_gate 零事件）；down 放行
            assertThat(ruleIds).doesNotContain("eng_price_up_gate");
            JsonNode down = aliceFrames.stream()
                    .filter(f -> "eng_price_down_gate".equals(f.path("rule_id").asText()))
                    .findFirst().orElseThrow();
            assertThat(down.path("price").asDouble()).isEqualTo(19.0);

            // 密钥不回显（§9.4）
            assertThat(aliceFrames.toString()).doesNotContain(SECRET);

            // 多用户隔离：bob 规则独立命中一帧（按 username 定向）
            bobStream.body().awaitLine(l -> l.contains("event:strategy_alert"),
                    Duration.ofSeconds(15));
            String bobData = bobStream.body().awaitLine(l -> l.startsWith("data:"),
                    Duration.ofSeconds(5));
            assertThat(JSON.readTree(bobData.substring("data:".length())).at("/alerts/0")
                    .path("rule_id").asText()).isEqualTo("bob_price_rule");
            aliceStream.body().assertNoLine(l -> l.contains("bob_price_rule"),
                    Duration.ofSeconds(2));

            // 竞价轮：3002 → 跳过留痕（status 可查）
            assertThat(engine.status().get("auction_skip_reason")).isNotNull();
        } finally {
            aliceStream.body().cancel();
            bobStream.body().cancel();
        }

        // 落库面：alice 5 行、bob 1 行（互不串扰）
        assertThat(alertsOf(alice).at("/body/total").asLong()).isEqualTo(5);
        assertThat(alertsOf(bob).at("/body/total").asLong()).isEqualTo(1);

        // 外推收口：alice 5 投（有路由），header 携 secret，正文无明文 secret
        awaitAssert(() -> assertThat(
                WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/engine"))).size())
                .isEqualTo(5));
        var requests = WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/engine")));
        assertThat(requests.get(0).getHeader("X-Notify-Token")).isEqualTo(SECRET);
        String body = new String(requests.get(0).getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(body).doesNotContain(SECRET);

        // strategy 首轮只记基线（TSP 镜像）：零策略事件
        assertThat(alertsByRule(alertsOf(alice), "eng_strategy_streak")).isEmpty();
        assertThat(alertsByRule(alertsOf(alice), "eng_strategy_exit_gate")).isEmpty();
        // 纯 truth 信号规则零误报；ladder 主轮官方池缺失 → 本地回退（无封单口径
        // fail-closed 零事件——票06 引擎已接线求值）；空组零告警
        assertThat(alertsByRule(alertsOf(alice), "eng_signal_truth_only")).isEmpty();
        assertThat(alertsByRule(alertsOf(alice), "eng_skip_ladder")).isEmpty();
        assertThat(alertsByRule(alertsOf(alice), "eng_group_empty")).isEmpty();
    }

    @Test
    @Order(2)
    void secondTickStrategyDiffFiresAndCooldownSuppresses() throws Exception {
        // 池基线（首轮已记 {600001.SH}）之上新增标的 → 入场集 diff 产生「当期新入场」
        seed(NEW_STREAK, i -> switch (i) {
            case 4 -> 22.0;
            case 5 -> 24.2;
            default -> 10.0;
        }, i -> switch (i) {
            case 4 -> 1;
            case 5 -> 2;
            default -> 0;
        });
        engine.onQuoteTick();

        // cooldown：price/signal/date 族二轮零重复（各自规则×标的键去重）
        assertThat(alertsByRule(alertsOf(alice), "eng_price_drop")).hasSize(1);
        assertThat(alertsByRule(alertsOf(alice), "eng_date_reminder")).hasSize(1);
        assertThat(alertsByRule(alertsOf(alice), "eng_signal_truth_or")).hasSize(1);

        // strategy 次轮：入场集 diff = {600003.SH} → buy_signal + pool_entry 两事件
        List<JsonNode> buys = alertsByRule(alertsOf(alice), "eng_strategy_streak");
        assertThat(buys).hasSize(2);
        assertThat(buys).extracting(a -> a.path("type").asText())
                .containsExactlyInAnyOrder("buy_signal", "pool_entry");
        JsonNode buy = buys.get(0);
        assertThat(buy.path("source").asText()).isEqualTo("strategy");
        assertThat(buy.path("symbol").asText()).isEqualTo(NEW_STREAK);
        assertThat(buy.path("strategy_id").asText()).isEqualTo("consecutive_limit_ups");
        assertThat(buy.path("price").asDouble()).isEqualTo(24.2);   // 无快照 → enriched close
        assertThat(buy.path("message").asText()).containsAnyOf("买入信号", "进入选股结果");

        // exit 门规则：direction=exit 只放行出场侧 → 入场事件不产生
        assertThat(alertsByRule(alertsOf(alice), "eng_strategy_exit_gate")).isEmpty();

        // bob 无新事件（规则已冷却）
        assertThat(alertsOf(bob).at("/body/total").asLong()).isEqualTo(1);
    }

    @Test
    @Order(3)
    void thirdTickQuietAndEngineStateObservable() throws Exception {
        engine.onQuoteTick();
        // 全部冷却 + 策略 diff 空 → 零新增
        assertThat(alertsOf(alice).at("/body/total").asLong()).isEqualTo(7);

        var status = engine.status();
        assertThat(status.get("enabled")).isEqualTo(true);
        assertThat(((Number) status.get("tick_count")).longValue()).isGreaterThanOrEqualTo(3);
        assertThat(((Number) status.get("cooldown_entries")).longValue()).isGreaterThanOrEqualTo(5);
        assertThat(((Number) status.get("strategy_pool_entries")).longValue()).isEqualTo(2);
        assertThat(status.get("last_error")).isNull();
    }

    @Test
    @Order(4)
    void auctionRoundFiresWithAuctionPriceWhenReady() throws Exception {
        createRule(alice, """
                {"id":"eng_price_auction","name":"竞价突破","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1605}]}
                """);
        // 主轮覆盖源（快照 1600）不满足 >1605 → 该规则仅竞价轮可命中
        try {
            stubAuctionReady();
            NOW.set(Instant.parse("2026-07-10T01:21:00Z"));   // 09:21，仍在竞价窗口；拨钟破缓存 TTL
            engine.onQuoteTick();

            List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_price_auction");
            assertThat(hits).hasSize(1);
            JsonNode event = hits.get(0);
            assertThat(event.path("source").asText()).isEqualTo("price");
            assertThat(event.path("price").asDouble()).isEqualTo(1666.0);   // 竞价价（快照 1600/拟收 1500 均非）
            assertThat(event.path("change_pct").asDouble())
                    .isCloseTo(0.041, org.assertj.core.data.Offset.offset(1e-9));   // auction_pct 4.1% → 小数
            assertThat(event.path("message").asText()).contains("现价 1666");

            // 竞价就绪 → 跳过原因清空
            assertThat(engine.status().get("auction_skip_reason")).isNull();

            // 主轮同规则已被竞价命中冷却（cooldown 共享）：无重复
            assertThat(alertsOf(alice).at("/body/total").asLong()).isEqualTo(8);
        } finally {
            FUYAO.resetAll();
            stubAuctionNotReady();
        }
    }

    @Test
    @Order(5)
    void postMarketCallbackRunsDateFamilyOnly() throws Exception {
        createRule(alice, """
                {"id":"eng_date_lead","name":"解禁提前提醒","type":"date","scope":"symbols",
                 "symbols":["600519.SH"],"remind_date":"2026-07-12","lead_days":3,
                 "message":"解禁提醒"}
                """);

        // 非盘后管道回调 → 引擎不动作
        engine.onPipelineSucceeded("pre-market", LAST);
        assertThat(alertsByRule(alertsOf(alice), "eng_date_lead")).isEmpty();

        // 盘后管道 SUCCEEDED → date/日频族评估：lead 窗口内命中（remain 2 天）
        engine.onPipelineSucceeded("post-market", LAST);
        List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_date_lead");
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).path("message").asText()).contains("2天后到期");
        assertThat(hits.get(0).path("type").asText()).isEqualTo("date_reminder");

        // date 族之外不重跑（price/strategy 零新增）
        assertThat(alertsOf(alice).at("/body/total").asLong()).isEqualTo(9);
        assertThat(engine.status().get("post_market_date")).isEqualTo(LAST.toString());
    }

    @Test
    @Order(6)
    void strategyPoolExitFiresAfterFixtureFlip() throws Exception {
        // 翻转 fixture：600001.SH 当日不再涨停锁板（streak 0）→ 入场池缩减
        List<EnrichedRow> rows = new ArrayList<>();
        LocalDate day = LAST;
        double close = 9.9;
        KlineRow raw = new KlineRow(STREAK, day, close * 0.995, close * 1.01, close * 0.99,
                close, 1_900_000.0, 5e8 + 5 * 1e5);
        rows.add(EnrichedRow.builder(raw, raw)
                .streaks(new LimitStreak(0, 0))
                .turnoverRate(5.0)
                .build());
        enrichedRepository.upsert(rows);

        engine.onQuoteTick();

        // pool_exit = 上期入场集 − 当期（direction=exit 放行出场侧；sell 通道无信号）
        // 上期池 = {600001, 600003}，当期 = {600003} → pool_exit 600001
        List<JsonNode> exits = alertsByRule(alertsOf(alice), "eng_strategy_exit_gate");
        assertThat(exits).hasSize(1);
        assertThat(exits.get(0).path("type").asText()).isEqualTo("pool_exit");
        assertThat(exits.get(0).path("symbol").asText()).isEqualTo(STREAK);
        // 入场侧规则：buy/pool_entry diff 为空、pool_exit 不在 notify_events → 零新增
        assertThat(alertsByRule(alertsOf(alice), "eng_strategy_streak")).hasSize(2);
    }

    // ================================================================ 票06 四类型

    static final String ABN = "600100.SH";   // abnormal 边缘触发标的

    @Test
    @Order(7)
    void ladderAuctionRoundFiresWithUnmatchedSeal() throws Exception {
        NOW.set(Instant.parse("2026-07-10T01:23:00Z"));   // 竞价窗口内（时钟保持单调）
        // 还原 STREAK 当日连板（Order 6 的策略 fixture 翻转曾将其清零——竞价触板
        // 判定要求前日连板/梯队视野成立）
        List<EnrichedRow> restore = new ArrayList<>();
        KlineRow streakRow = new KlineRow(STREAK, LAST, 13.31 * 0.995, 13.31, 13.31 * 0.99,
                13.31, 1_900_000.0, 5e8 + 5 * 1e5);
        restore.add(EnrichedRow.builder(streakRow, streakRow)
                .streaks(new LimitStreak(3, 0))
                .turnoverRate(5.0)
                .build());
        enrichedRepository.upsert(restore);
        createRule(alice, """
                {"id":"eng_ladder_auction","name":"竞价封单预警","type":"ladder","scope":"symbols",
                 "symbols":["%s"],"metric":"sealed_vol","threshold":100,"direction":"up"}
                """.formatted(STREAK));
        // 竞价快照：600001 触板（昨收 12.1 × 1.1 = 13.31）+ 未匹配量 50 手 = 竞价封单
        FUYAO.resetAll();
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/auction/snapshot"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r","data":{
                                  "timestamp":1783190400000,"auction_phase":"live","data_status":"matching","total":1,
                                  "item":[{"thscode":"%s","ticker":"600001","name":"连板序列股",
                                           "auction_price":13.31,"auction_pct":10.0,"auction_volume":300.0,
                                           "auction_amount":399300.0,"auction_unmatched":50.0,
                                           "pre_close_price":12.1,"open_price":null,"last_price":null,
                                           "float_market_cap":null}]}}
                                """.formatted(STREAK))));
        try {
            engine.onQuoteTick();
            // 主轮官方池缺失（本单未 stub 池端点）→ 本地回退零命中；竞价轮触板命中
            List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_ladder_auction");
            assertThat(hits).hasSize(1);
            JsonNode event = hits.get(0);
            assertThat(event.path("type").asText()).isEqualTo("炸板预警");
            assertThat(event.path("sealed_value").asDouble()).isEqualTo(50.0);   // auction_unmatched 手
            assertThat(event.path("sealed_mode").asText()).isEqualTo("auction");
            assertThat(event.path("boards").asInt()).isEqualTo(4);   // 前日连板 3 + 1
            assertThat(event.path("price").asDouble()).isEqualTo(13.31);
            // 存量同参 amount 规则（票05 skip 规则）竞价轮同样命中（66,550 元 ≤ 1000 万）
            assertThat(alertsByRule(alertsOf(alice), "eng_skip_ladder")).hasSize(1);
        } finally {
            FUYAO.resetAll();
            stubAuctionNotReady();
        }
    }

    @Test
    @Order(8)
    void ladderFiresOnOfficialPoolFixtureAndStaysCool() throws Exception {
        NOW.set(Instant.parse("2026-07-10T02:00:00Z"));   // 竞价窗口外：官方池走主轮
        createRule(alice, """
                {"id":"eng_ladder_official","name":"梯队封单预警","type":"ladder","scope":"symbols",
                 "symbols":["%s"],"metric":"sealed_amount","threshold":10000000,"direction":"up"}
                """.formatted(STREAK));
        stubOfficialPools();
        try {
            engine.onQuoteTick();
            // 官方池口径：seal_money 520 万 ≤ 阈值 1000 万 → 炸板预警
            List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_ladder_official");
            assertThat(hits).hasSize(1);
            JsonNode event = hits.get(0);
            assertThat(event.path("source").asText()).isEqualTo("ladder");
            assertThat(event.path("type").asText()).isEqualTo("炸板预警");
            assertThat(event.path("symbol").asText()).isEqualTo(STREAK);
            assertThat(event.path("sealed_value").asDouble()).isEqualTo(5_200_000.0);
            assertThat(event.path("sealed_metric").asText()).isEqualTo("sealed_amount");
            assertThat(event.path("sealed_mode").asText()).isEqualTo("official");
            assertThat(event.path("boards").asInt()).isEqualTo(3);
            assertThat(event.path("price").asDouble()).isEqualTo(13.31);
            assertThat(event.path("message").asText()).contains("封单").contains("万元");

            // cooldown 去重（ladder 键 = ruleId|symbol|ladder；竞价轮已命中的存量
            // 规则/竞价规则均不因主轮重复）
            engine.onQuoteTick();
            assertThat(alertsByRule(alertsOf(alice), "eng_ladder_official")).hasSize(1);
            assertThat(alertsByRule(alertsOf(alice), "eng_skip_ladder")).hasSize(1);
            assertThat(alertsByRule(alertsOf(alice), "eng_ladder_auction")).hasSize(1);
        } finally {
            FUYAO.resetAll();
            stubAuctionNotReady();
        }
    }

    @Test
    @Order(9)
    void volumeDeltaWindowDeltaFiresAfterColdStart() throws Exception {
        // 拨到连续竞价（10:05，差分状态机仅在连续竞价时段产差值）
        NOW.set(Instant.parse("2026-07-10T02:05:00Z"));
        createRule(alice, """
                {"id":"eng_vd_surge","name":"盘中放量","type":"volume_delta","scope":"symbols",
                 "symbols":["%s"],"metric":"volume","threshold_volume":500,"window_minutes":1}
                """.formatted(FLAT));
        // 全标的快照带量（FLAT 1000 手起步；其余标的同量不参与 VD 规则）
        seedVolumeSnapshots(1000.0);

        engine.onQuoteTick();
        // 冷启动（工单声明语义）：序列无 prev → 本轮不产差值不触发
        assertThat(alertsByRule(alertsOf(alice), "eng_vd_surge")).isEmpty();

        seedVolumeSnapshots(2000.0);
        engine.onQuoteTick();
        // 窗口差分 = 2000 − 1000 = 1000 手 ≥ 500 → 命中
        List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_vd_surge");
        assertThat(hits).hasSize(1);
        JsonNode event = hits.get(0);
        assertThat(event.path("source").asText()).isEqualTo("volume_delta");
        assertThat(event.path("type").asText()).isEqualTo("轮询放量");
        assertThat(event.path("symbol").asText()).isEqualTo(FLAT);
        assertThat(event.path("price").asDouble()).isEqualTo(19.0);
        assertThat(event.path("volume_delta").asDouble()).isEqualTo(1000.0);
        assertThat(event.path("volume_delta_window").asInt()).isEqualTo(1);
        assertThat(event.path("message").asText()).contains("1分钟增量").contains("500 手");

        // cooldown 去重：量继续爬（窗口差分仍 ≥ 阈值）→ 冷却窗内不重复
        seedVolumeSnapshots(3000.0);
        engine.onQuoteTick();
        assertThat(alertsByRule(alertsOf(alice), "eng_vd_surge")).hasSize(1);
    }

    @Test
    @Order(10)
    void marketRuleSkipsWithoutProductThenFires() throws Exception {
        NOW.set(Instant.parse("2026-07-10T02:08:00Z"));
        createRule(alice, """
                {"id":"eng_market_hot","name":"市场过热","type":"market","scope":"all",
                 "conditions":[{"field":"market_temperature","op":">","value":60}]}
                """);
        // 产物缺失：跳过 + 留痕（读取面动态 runtime_warning 由 MonitorApiFlowTest 面）
        engine.onQuoteTick();
        assertThat(alertsByRule(alertsOf(alice), "eng_market_hot")).isEmpty();
        assertThat(engine.status().get("market_skip_reason")).isNotNull();

        // M2-05 产物落盘（温度计 72 > 60）→ 命中
        marketIndicatorRepository.upsert(LAST, new com.cosine.stock.domain.indicator.MarketIndicators(
                new com.cosine.stock.domain.indicator.MarketIndicators.Breadth(
                        100, 50, 40, 30, 0.5, 0.4, 0.3, 60, 100),
                new com.cosine.stock.domain.indicator.MarketIndicators.Concentration(0.35, 0.4),
                new com.cosine.stock.domain.indicator.MarketIndicators.Temperature(
                        70.0, 65.0, 80.0, 75.0, 72.0),
                1050.0));
        engine.onQuoteTick();
        List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_market_hot");
        assertThat(hits).hasSize(1);
        JsonNode event = hits.get(0);
        assertThat(event.path("source").asText()).isEqualTo("market");
        assertThat(event.path("type").asText()).isEqualTo("market");
        assertThat(event.path("symbol").asText()).isEmpty();
        assertThat(event.path("message").asText()).contains("市场温度计");
        assertThat(engine.status().get("market_skip_reason")).isNull();

        // cooldown 去重：市场行同值连刷不重复
        engine.onQuoteTick();
        assertThat(alertsByRule(alertsOf(alice), "eng_market_hot")).hasSize(1);
    }

    @Test
    @Order(11)
    void abnormalEdgeTriggersOnlyOnFalseToTrueCrossing() throws Exception {
        NOW.set(Instant.parse("2026-07-10T02:10:00Z"));
        // 3 日累计涨幅 10% → 主板接近度 0.5（阈值 70% 之下）
        seed(ABN, i -> i >= 4 ? 11.0 : 10.0, i -> 0);
        createRule(alice, """
                {"id":"eng_abnormal_edge","name":"异动边缘","type":"abnormal","scope":"symbols",
                 "symbols":["%s"],"threshold_pct":70,"direction":"both","abnormal_window":"any",
                 "cooldown_seconds":0}
                """.formatted(ABN));

        // 首轮观测不触发（TSP 边缘语义：防新建规则瞬间刷屏）
        engine.onQuoteTick();
        assertThat(alertsByRule(alertsOf(alice), "eng_abnormal_edge")).isEmpty();

        // 翻转 fixture：3 日动量 11.5/10−1 = 15% → 接近度 0.75 ≥ 0.7 → False→True 告警
        List<com.cosine.stock.domain.indicator.EnrichedRow> rows = new ArrayList<>();
        double close = 11.5;
        com.cosine.stock.domain.market.KlineRow raw = new com.cosine.stock.domain.market.KlineRow(
                ABN, LAST, close * 0.995, close * 1.01, close * 0.99, close, 1_500_000.0, 5e8);
        rows.add(com.cosine.stock.domain.indicator.EnrichedRow.builder(raw, raw)
                .streaks(new com.cosine.stock.domain.indicator.LimitStreak(0, 0))
                .turnoverRate(5.0)
                .build());
        enrichedRepository.upsert(rows);
        engine.onQuoteTick();
        List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_abnormal_edge");
        assertThat(hits).hasSize(1);
        JsonNode event = hits.get(0);
        assertThat(event.path("source").asText()).isEqualTo("abnormal");
        assertThat(event.path("type").asText()).isEqualTo("abnormal_up");
        assertThat(event.path("abnormal_window").asText()).isEqualTo("3d");
        assertThat(event.path("abnormal_closeness").asDouble())
                .isCloseTo(0.75, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(event.path("abnormal_threshold").asDouble()).isEqualTo(0.2);
        assertThat(event.path("message").asText()).contains("3d偏离值").contains("主板")
                .contains("接近异常波动阈值");
        assertThat(event.path("abnormal_labels").isArray()).isTrue();

        // 持续超阈不重复（边缘语义而非 cooldown——cooldown_seconds=0 恒可触发）
        engine.onQuoteTick();
        assertThat(alertsByRule(alertsOf(alice), "eng_abnormal_edge")).hasSize(1);
    }

    // ================================================================ 票07 异动解释层

    static final String ABN2 = "600700.SH";   // 注入面标的（此前订单未拉取过——缓存冷）
    static final String ABN3 = "600800.SH";   // 降级面标的

    static void stubAnomalyOk() {
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r","data":{
                                  "timestamp":1783190400000,"item":[
                                   {"stock_name":"异动注入股",
                                    "analysis_content":"主力资金持续流入，题材催化集中发酵",
                                    "keyword_list":["主力净流入","板块异动"],
                                    "thscode":"%s","tag_name":"大幅上涨"}]}}
                                """.formatted(ABN2))));
    }

    static void stubAnomalyNotReady() {
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(ERROR_3002)));
    }

    @Test
    @Order(12)
    void abnormalAlertCarriesFuyaoReasonAcrossSsePersistAndNotify() throws Exception {
        NOW.set(Instant.parse("2026-07-10T02:15:00Z"));
        // 3 日累计 10% → 接近度 0.5（阈值 70% 之下：观测不触发）
        seed(ABN2, i -> i >= 4 ? 11.0 : 10.0, i -> 0);
        createRule(alice, """
                {"id":"eng_abnormal_reason","name":"异动带因","type":"abnormal","scope":"symbols",
                 "symbols":["%s"],"threshold_pct":70,"direction":"both","abnormal_window":"any",
                 "cooldown_seconds":0}
                """.formatted(ABN2));
        stubAnomalyOk();   // 竞价 3002 stub 保持：anomaly stub 与其并存

        SseConnect stream = openStream(alice);
        try {
            // 首轮观测不触发（边缘语义）
            engine.onQuoteTick();
            assertThat(alertsByRule(alertsOf(alice), "eng_abnormal_reason")).isEmpty();

            // 翻转 fixture：3d 15% → 接近度 0.75 ≥ 0.7 → 触发 + 原因注入
            List<com.cosine.stock.domain.indicator.EnrichedRow> rows = new ArrayList<>();
            double close = 11.5;
            com.cosine.stock.domain.market.KlineRow raw = new com.cosine.stock.domain.market.KlineRow(
                    ABN2, LAST, close * 0.995, close * 1.01, close * 0.99, close, 1_500_000.0, 5e8);
            rows.add(com.cosine.stock.domain.indicator.EnrichedRow.builder(raw, raw)
                    .streaks(new com.cosine.stock.domain.indicator.LimitStreak(0, 0))
                    .turnoverRate(5.0)
                    .build());
            enrichedRepository.upsert(rows);
            engine.onQuoteTick();

            // SSE strategy_alert 帧同带原因文案
            stream.body().awaitLine(l -> l.contains("主力资金持续流入"), Duration.ofSeconds(15));
        } finally {
            stream.body().cancel();
        }

        // 落库事件：message 追加「原因:」+ anomaly_* ext 三键
        List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_abnormal_reason");
        assertThat(hits).hasSize(1);
        JsonNode event = hits.get(0);
        assertThat(event.path("message").asText()).contains("原因:").contains("主力资金持续流入，题材催化集中发酵");
        assertThat(event.path("anomaly_reason").asText()).contains("主力资金持续流入");
        assertThat(event.path("anomaly_labels").asText()).isEqualTo("大幅上涨");
        assertThat(event.path("anomaly_keywords").isArray()).isTrue();
        assertThat(event.path("anomaly_keywords").get(0).asText()).isEqualTo("主力净流入");
        assertThat(event.path("anomaly_keywords").get(1).asText()).isEqualTo("板块异动");

        // 外推收口：MONITOR_HIT webhook 正文携带原因文案
        awaitAssert(() -> {
            var requests = WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/engine")));
            assertThat(requests).isNotEmpty();
            assertThat(requests.stream().anyMatch(r -> new String(r.getBody(),
                    java.nio.charset.StandardCharsets.UTF_8).contains("原因: 主力资金持续流入")))
                    .isTrue();
        });
    }

    @Test
    @Order(13)
    void abnormalAlertDegradesToNoReasonWhenAnomalyNotReady() throws Exception {
        NOW.set(Instant.parse("2026-07-10T02:20:00Z"));
        FUYAO.resetAll();
        stubAuctionNotReady();
        stubAnomalyNotReady();   // 3002 未就绪
        seed(ABN3, i -> i >= 4 ? 11.0 : 10.0, i -> 0);
        createRule(alice, """
                {"id":"eng_abnormal_degrade","name":"异动降级","type":"abnormal","scope":"symbols",
                 "symbols":["%s"],"threshold_pct":70,"direction":"both","abnormal_window":"any",
                 "cooldown_seconds":0}
                """.formatted(ABN3));

        engine.onQuoteTick();   // 首轮观测
        assertThat(alertsByRule(alertsOf(alice), "eng_abnormal_degrade")).isEmpty();

        List<com.cosine.stock.domain.indicator.EnrichedRow> rows = new ArrayList<>();
        double close = 11.5;
        com.cosine.stock.domain.market.KlineRow raw = new com.cosine.stock.domain.market.KlineRow(
                ABN3, LAST, close * 0.995, close * 1.01, close * 0.99, close, 1_500_000.0, 5e8);
        rows.add(com.cosine.stock.domain.indicator.EnrichedRow.builder(raw, raw)
                .streaks(new com.cosine.stock.domain.indicator.LimitStreak(0, 0))
                .turnoverRate(5.0)
                .build());
        enrichedRepository.upsert(rows);
        engine.onQuoteTick();

        // 降级不阻塞主路径：告警照常落库/SSE/外推，但无原因不补造文案
        List<JsonNode> hits = alertsByRule(alertsOf(alice), "eng_abnormal_degrade");
        assertThat(hits).hasSize(1);
        JsonNode event = hits.get(0);
        assertThat(event.path("message").asText()).doesNotContain("原因:");
        assertThat(event.has("anomaly_reason")).isFalse();
        assertThat(event.path("source").asText()).isEqualTo("abnormal");
    }

    /** 全标的快照重种（统一带量：volume 入参 + 既有价/涨跌幅语义不变）。 */
    void seedVolumeSnapshots(double volume) {
        snapshotCache.replaceAll(List.of(
                new com.cosine.stock.domain.market.SnapshotQuote(
                        MOUTAI, "贵州茅台", 1600.0, 1684.21, null, null, null, volume, volume * 1e4,
                        -5.0, NOW.get().toEpochMilli()),
                new com.cosine.stock.domain.market.SnapshotQuote(
                        FLAT, "平安银行", 19.0, 20.0, null, null, null, volume, volume * 1e4,
                        -5.0, NOW.get().toEpochMilli()),
                new com.cosine.stock.domain.market.SnapshotQuote(
                        STREAK, "连板序列股", 13.31, 12.1, null, null, null, volume, volume * 1e4,
                        10.0, NOW.get().toEpochMilli())));
    }

    // ================================================================ 票08 lots 持仓提醒

    /** lot 快照面重种（与 seedVolumeSnapshots 同价，无量——lot 到价不走量面）。 */
    void reseedLotPriceSnapshots() {
        seedVolumeSnapshots(1000.0);
    }

    String createLot(String body) throws Exception {
        JsonNode resp = call(alice, "POST", "/api/lots", body);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        return resp.at("/body/lot/id").asText();
    }

    List<JsonNode> lotAlerts() throws Exception {
        List<JsonNode> out = new ArrayList<>();
        alertsOf(alice).at("/body/alerts").forEach(a -> {
            if ("lot".equals(a.path("source").asText())) {
                out.add(a);
            }
        });
        return out;
    }

    List<JsonNode> alertsByRuleId(List<JsonNode> alerts, String ruleId) {
        List<JsonNode> out = new ArrayList<>();
        alerts.forEach(a -> {
            if (ruleId.equals(a.path("rule_id").asText())) {
                out.add(a);
            }
        });
        return out;
    }

    /**
     * 票08 到价提醒端到端：lots HTTP 登记 → 引擎每轮现读 lots 派生虚拟 price 规则
     * → 快照价命中 → source='lot' 事件（止盈到位/止损预警 + lot_id/target_price/
     * stop_price ext）经 alerts 落库 + SSE strategy_alert + MONITOR_HIT webhook 外推
     * 全链。联动即时生效：POST 后第一轮 onQuoteTick 即触发（无缓存无重启）。
     */
    @Test
    @Order(14)
    void lotPriceAlertsFireFullChainWithLotContext() throws Exception {
        NOW.set(Instant.parse("2026-07-10T02:25:00Z"));   // 10:25 连续竞价（非竞价窗口）
        reseedLotPriceSnapshots();
        // lot A：茅台 cost 1500 target 5% → 目标价 1575，快照 1600 ≥ 1575 → 止盈到位
        String lotA = createLot("""
                {"symbol":"600519.SH","qty":100,"cost_price":1500,
                 "target_pct":5,"stop_pct":0}
                """);
        // lot B：平安 cost 20 stop 5% → 止损价 19，快照 19 ≤ 19 → 止损预警（目标 50% 未到）
        String lotB = createLot("""
                {"symbol":"000001.SZ","qty":200,"cost_price":20,
                 "target_pct":50,"stop_pct":5}
                """);

        SseConnect stream = openStream(alice);
        int webhookBefore = WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/engine"))).size();
        try {
            engine.onQuoteTick();

            // SSE 两帧（止盈 + 止损；按 source='lot' 过滤——既有规则冷却窗过期后
            // 可能同轮复燃，非本单断言面），rule_id 位 = lot_{id}_p（per-lot 冷却载体）
            List<JsonNode> frames = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                stream.body().awaitLine(l -> l.contains("event:strategy_alert"),
                        Duration.ofSeconds(15));
                String data = stream.body().awaitLine(l -> l.startsWith("data:")
                        && l.contains("\"source\":\"lot\""), Duration.ofSeconds(5));
                frames.add(JSON.readTree(data.substring("data:".length())).at("/alerts/0"));
            }
            List<String> ruleIds = new ArrayList<>();
            frames.forEach(f -> ruleIds.add(f.path("rule_id").asText()));
            assertThat(ruleIds).containsExactlyInAnyOrder("lot_" + lotA + "_p", "lot_" + lotB + "_p");
            // 密钥不回显（§9.4）
            assertThat(frames.toString()).doesNotContain(SECRET);
        } finally {
            stream.body().cancel();
        }

        // 落库面逐键断言
        List<JsonNode> alerts = lotAlerts();
        assertThat(alerts).hasSize(2);
        JsonNode target = alertsByRuleId(alerts, "lot_" + lotA + "_p").get(0);
        assertThat(target.path("type").asText()).isEqualTo("止盈到位");
        assertThat(target.path("symbol").asText()).isEqualTo(MOUTAI);
        assertThat(target.path("name").asText()).isEqualTo("贵州茅台");
        assertThat(target.path("price").asDouble()).isEqualTo(1600.0);   // 快照价口径
        assertThat(target.path("change_pct").asDouble()).isEqualTo(-0.05);
        assertThat(target.path("severity").asText()).isEqualTo("warn");
        assertThat(target.path("lot_id").asText()).isEqualTo(lotA);
        assertThat(target.path("target_price").asDouble()).isEqualTo(1575.0);
        assertThat(target.path("stop_price").isNull()).isTrue();
        assertThat(target.path("message").asText()).contains("止盈到位").contains("1600.0")
                .contains("目标价 1575.0").contains("100股");
        JsonNode stop = alertsByRuleId(alerts, "lot_" + lotB + "_p").get(0);
        assertThat(stop.path("type").asText()).isEqualTo("止损预警");
        assertThat(stop.path("price").asDouble()).isEqualTo(19.0);
        assertThat(stop.path("lot_id").asText()).isEqualTo(lotB);
        assertThat(stop.path("stop_price").asDouble()).isEqualTo(19.0);
        assertThat(stop.path("target_price").asDouble()).isEqualTo(30.0);
        assertThat(stop.path("message").asText()).contains("止损预警").contains("止损价 19.0");

        // 外推收口：MONITOR_HIT webhook 正文携带 lot 告警文案
        awaitAssert(() -> assertThat(
                WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/engine"))).size())
                .isGreaterThanOrEqualTo(webhookBefore + 2));
        var requests = WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/engine")));
        assertThat(requests.stream().anyMatch(r -> new String(r.getBody(),
                java.nio.charset.StandardCharsets.UTF_8).contains("止盈到位"))).isTrue();
    }

    /** 到期提醒端到端 + cooldown 幂等：per-day 冷却键（lot_{id}_d|_date_{today}）、
     *  到价 per-lot 冷却二轮不重复。 */
    @Test
    @Order(15)
    void lotDateReminderFiresOncePerDayAndPriceCooldownHolds() throws Exception {
        // lot C：纯到期提醒（pct 全零 + remind_date 今日 → priceRule null 不产生到价面）
        String lotC = createLot("""
                {"symbol":"600001.SH","qty":200,"cost_price":10,
                 "remind_date":"2026-07-10","lead_days":2}
                """);
        int webhookBefore = WEBHOOK.findAll(postRequestedFor(urlPathEqualTo("/hook/engine"))).size();
        engine.onQuoteTick();

        List<JsonNode> dates = alertsByRuleId(lotAlerts(), "lot_" + lotC + "_d");
        assertThat(dates).hasSize(1);
        JsonNode event = dates.get(0);
        assertThat(event.path("source").asText()).isEqualTo("lot");
        assertThat(event.path("type").asText()).isEqualTo("到期提醒");
        assertThat(event.path("symbol").asText()).isEqualTo(STREAK);
        assertThat(event.path("lot_id").asText()).isEqualTo(lotC);
        assertThat(event.path("message").asText()).contains("批次到期").contains("600001.SH")
                .contains("200股").contains("今日到期");

        // 二轮幂等：到价（per-lot 86400s）与到期（per-day 键）均不重复
        engine.onQuoteTick();
        assertThat(lotAlerts()).hasSize(3);
        assertThat(alertsByRuleId(lotAlerts(), "lot_" + lotC + "_d")).hasSize(1);
    }

    /** 删除 lot 即撤销：批次删光后（冷却经拨钟过期）不再触发——与冷却静默可区分。 */
    @Test
    @Order(16)
    void deletedLotStopsFiringAfterCooldownExpires() throws Exception {
        // 先证「批次存活 + 冷却过期 → 会再触发」的对照面：新 lot E 触发一次
        NOW.set(Instant.parse("2026-07-10T02:30:00Z"));
        reseedLotPriceSnapshots();
        String lotE = createLot("""
                {"symbol":"600001.SH","qty":100,"cost_price":10,"target_pct":5}
                """);   // 目标价 10.5，快照 13.31 → 止盈到位
        engine.onQuoteTick();
        assertThat(alertsByRuleId(lotAlerts(), "lot_" + lotE + "_p")).hasSize(1);

        // 删除全部批次（E/A/B/C），拨钟 +2 天（>86400s 冷却过期）
        for (JsonNode l : call(alice, "GET", "/api/lots", null).at("/body/lots")) {
            assertThat(call(alice, "DELETE", "/api/lots/" + l.get("id").asText(), null)
                    .get("status").asInt()).isEqualTo(200);
        }
        NOW.set(Instant.parse("2026-07-12T02:30:00Z"));   // 10:30，非竞价窗口
        engine.onQuoteTick();

        // 判定：lot 命名空间零新增（若批次仍存活，冷却过期后会再触发——对照面成立）
        assertThat(lotAlerts().size()).isEqualTo(4);   // A/B/C/E 各一次，无复活
        assertThat(alertsByRuleId(lotAlerts(), "lot_" + lotE + "_p")).hasSize(1);
    }

    /** 官方涨停池 fixture：600001 封单 520 万（≤ eng_ladder_official 阈值 1000 万）。 */
    void stubOfficialPools() {
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/special-data/limit-up-pool"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r","data":{
                                  "timestamp":1783190400000,
                                  "pagination":{"total":1,"pages":1,"size":200,"page":1},
                                  "item":[{"thscode":"%s","ticker":"600001","name":"连板序列股",
                                           "is_st":false,"is_new":false,"last_price":13.31,
                                           "price_change_ratio_pct":10.0,"limit_up_time":"09:32:00",
                                           "limit_up_reason":"题材","continue_day_text":"3 连板",
                                           "continue_day_cnt":3,"seal_money":5200000.0,
                                           "max_seal_money":6100000.0}]}}
                                """.formatted(STREAK))));
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/special-data/limit-break-pool"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r","data":{
                                  "timestamp":1783190400000,
                                  "pagination":{"total":0,"pages":0,"size":200,"page":1},
                                  "item":[]}}
                                """)));
        // 连板天梯矩阵容错缺失（fetchLadderBoards 空 map，不影响官方池口径成立）
    }
}
