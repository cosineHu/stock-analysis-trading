package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * minute_fill 分钟级精确回测 HTTP 端到端（api-contract §2.8；上游 strategy_stream
 * 分钟K门控语义）：Pro+ 能力闸与本地分钟K覆盖闸放行后的<b>全链真跑</b>——
 * minute 分区注入 → 引擎按分钟价细化成交（config echo minute_fill=true +
 * execution 计数键在位 + 入场价 = 分钟价）。
 *
 * <p>分钟K设计：每标的每日两根同价分钟K（p = 当日收盘 × 1.01，量 100 手）——
 * 无论参考线走「开盘穿越」（开盘 ≥ ref → 按开盘）还是「VWAP 退化」，成交价都
 * 收敛到 p，断言与均线是否可用解耦。Pro+ 门控的拒绝分支（无能力 → SSE error
 * 事件）由 {@link BacktestApiFlowTest} 覆盖。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MinuteFillBacktestFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("backtest-minute-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.data.tickflow.tier", () -> "pro");   // kline.minute.batch 能力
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
    ParquetMinuteKlineRepository minuteRepository;

    static final List<LocalDate> DAYS = tradingDays(LocalDate.of(2026, 6, 1), 36);
    static final LocalDate FIRST = DAYS.get(0);
    static final LocalDate LAST = DAYS.get(DAYS.size() - 1);
    static final String STREAK = "600001.SH";
    static final String PLAIN = "000002.SZ";

    static List<LocalDate> tradingDays(LocalDate from, int count) {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = from;
        while (days.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    @BeforeAll
    void seed() {
        // 连板序列（末 4 日 1/2/3/4 板；min_boards=1 → 入场确定，open_t+1 次日成交）
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= DAYS.size(); i++) {
            LocalDate date = DAYS.get(i - 1);
            double close = i == 33 ? 11.0 : i == 34 ? 12.1 : i == 35 ? 13.31
                    : i == 36 ? 14.64 : 10.0;
            int streak = i >= 33 ? i - 32 : 0;
            double high = streak > 0 ? close : close * 1.01;
            KlineRow raw = new KlineRow(STREAK, date, close * 0.995, high, close * 0.99,
                    close, 1_000_000.0, 8e8);
            rows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(streak, 0))
                    .turnoverRate(5.0)
                    .build());
            if (rows.size() == 50) {
                enrichedRepository.upsert(rows);
                rows.clear();
            }
        }
        enrichedRepository.upsert(rows);
        List<EnrichedRow> plainRows = new ArrayList<>();
        for (int i = 1; i <= DAYS.size(); i++) {
            double close = 8.0 + i * 0.02;
            KlineRow raw = new KlineRow(PLAIN, DAYS.get(i - 1), close * 0.995, close * 1.01,
                    close * 0.99, close, 1_000_000.0, 3e8);
            plainRows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(0, 0))
                    .build());
        }
        enrichedRepository.upsert(plainRows);

        // 分钟分区：全区间 × 全标的 × 每日两根同价 bar（p = 收盘 × 1.01）
        List<MinuteKlineRow> minuteRows = new ArrayList<>();
        for (String symbol : List.of(STREAK, PLAIN)) {
            for (LocalDate date : DAYS) {
                double close = symbol.equals(STREAK)
                        ? closeOf(DAYS.indexOf(date)) : 8.0 + DAYS.indexOf(date) * 0.02 + 0.02;
                double p = close * 1.01;
                minuteRows.add(new MinuteKlineRow(symbol,
                        LocalDateTime.of(date, LocalDateTime.of(2026, 1, 1, 10, 0).toLocalTime()),
                        p, p, p, p, 100.0, p * 100.0 * 100));
                minuteRows.add(new MinuteKlineRow(symbol,
                        LocalDateTime.of(date, LocalDateTime.of(2026, 1, 1, 14, 0).toLocalTime()),
                        p, p, p, p, 100.0, p * 100.0 * 100));
            }
        }
        minuteRepository.upsert(minuteRows);
    }

    /** STREAK 收盘（1-based 日序，与 seed 同式）。 */
    static double closeOf(int zeroBasedIndex) {
        int i = zeroBasedIndex + 1;
        return i == 33 ? 11.0 : i == 34 ? 12.1 : i == 35 ? 13.31 : i == 36 ? 14.64 : 10.0;
    }

    // ---------------- AC ----------------

    private HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    private HttpClient loginClient(String username) throws Exception {
        HttpClient c = client();
        call(c, "POST", "/api/auth/register",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}");
        JsonNode login = call(c, "POST", "/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}");
        if (login.get("status").asInt() != 200) {
            throw new IllegalStateException("login failed: " + login);
        }
        return c;
    }

    private JsonNode call(HttpClient c, String method, String path, String jsonBody)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        b = "POST".equals(method)
                ? b.POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody))
                : b.GET();
        HttpResponse<String> raw = c.send(b.build(), HttpResponse.BodyHandlers.ofString());
        String body = raw.body() == null || raw.body().isEmpty() ? "null" : raw.body();
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + body + "}");
    }

    static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static String runBody(boolean minuteFill, String start, String end) {
        return """
                {"strategy_id":"consecutive_limit_ups","symbols":["%s","%s"],
                 "matching":"open_t+1","minute_fill":%s,
                 "params":{"consecutive_limit_ups":{"min_boards":1}},
                 "start":"%s","end":"%s"}""".formatted(STREAK, PLAIN, minuteFill, start, end);
    }

    @Test
    @Timeout(120)
    void minuteFillRunRefinesFillsFromMinutePartitions() throws Exception {
        HttpClient c = loginClient("mfbt");
        JsonNode resp = call(c, "POST", "/api/backtest/strategy/run",
                runBody(true, FIRST.toString(), LAST.toString()));
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("ok").asBoolean()).isTrue();
        // /strategy/run 为异步发起：终态经 run 端点幂等重取（同参复用已完成任务）
        JsonNode result = awaitRunResult(c, runBody(true, FIRST.toString(), LAST.toString()));
        // config echo：minute_fill 逐字回传
        assertThat(result.get("config").get("minute_fill").asBoolean()).isTrue();
        // 分钟价细化证据：i=33 信号（streak=1）→ open_t+1 于 i=34 成交，
        // 分钟价 p = 收盘(12.1) × 1.01（开盘穿越与 VWAP 两口径同收敛）
        double expectedFill = closeOf(33) * 1.01;
        boolean refined = false;
        for (JsonNode trade : result.get("trades")) {
            if (DAYS.get(33).toString().equals(trade.get("entry_date").asText())) {
                assertThat(trade.get("entry_price").asDouble()).isCloseTo(expectedFill,
                        within(1e-6));
                refined = true;
            }
        }
        assertThat(refined).as("i=34 的 open_t+1 成交应在场").isTrue();
        // execution 计数键在位（minute_fill 触发回退计数器随面注册）
        assertThat(result.get("stats").get("execution").has("sell_minute_trigger_fallback"))
                .isTrue();
    }

    /** /strategy/run 幂等重取直到终态（running → done）。 */
    private JsonNode awaitRunResult(HttpClient c, String body) throws Exception {
        for (int i = 0; i < 120; i++) {
            JsonNode resp = call(c, "POST", "/api/backtest/strategy/run", body);
            if (resp.get("status").asInt() == 200
                    && !"running".equals(resp.at("/body/status").asText())) {
                assertThat(resp.at("/body/status").asText()).isEqualTo("done");
                return resp.at("/body/result");
            }
            Thread.sleep(500);
        }
        throw new AssertionError("backtest run did not finish in 60s");
    }

    @Test
    @Timeout(60)
    void minuteFillCoverageGateFailsClosedWhenHistoryTooShort() throws Exception {
        HttpClient c = loginClient("mfbt2");
        // 起始日早于本地分钟K最早分区（FIRST）→ fail-closed error 事件（上游 SSE error 同语义）
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + "/api/backtest/strategy/stream"
                                + "?strategy_id=" + enc("consecutive_limit_ups")
                                + "&symbols=" + enc(STREAK + "," + PLAIN)
                                + "&matching=" + enc("open_t+1") + "&minute_fill=true"
                                + "&start=2020-01-01&end=" + LAST))
                .header("Accept", "text/event-stream")
                .GET().build();
        HttpResponse<InputStream> response = c.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                response.body(), StandardCharsets.UTF_8))) {
            String line;
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline && (line = r.readLine()) != null) {
                lines.add(line);
                if (line.startsWith("event:error")) {
                    lines.add(r.readLine());   // 紧随的 data 行（错误消息）
                    break;
                }
            }
        }
        String data = lines.stream().filter(l -> l.startsWith("data:")).reduce((a, b) -> b)
                .orElse("");
        JsonNode message = JSON.readTree(data.substring("data:".length()).trim());
        assertThat(message.get("message").asText()).contains("本地分钟K历史最早到");
        assertThat(message.get("message").asText()).contains("2020-01-01");
    }

    /**
     * REGIME 族 HTTP 契约（recompute → latest/states/history）：enriched 种子
     * （seed() 已落盘）→ 全量重算 36 日 → 聚合键/子分/phase 在位 → 查询面真值。
     */
    @Test
    @Timeout(120)
    void regimeRecomputeAndQueriesServeFromEnrichedSeed() throws Exception {
        HttpClient c = loginClient("mfbt3");
        JsonNode recompute = call(c, "POST", "/api/regime/recompute", null);
        assertThat(recompute.get("status").asInt()).isEqualTo(200);
        assertThat(recompute.at("/body/ok").asBoolean()).isTrue();
        assertThat(recompute.at("/body/computed").asInt()).isEqualTo(DAYS.size());
        assertThat(recompute.at("/body/phase_days").asInt()).isEqualTo(DAYS.size());
        assertThat(recompute.at("/body/mainline_rows").asInt()).isZero();
        // /latest：聚合键抽验（涨停日 i=34：STREAK 2 连板 → limit_up=1）
        JsonNode latest = call(c, "GET", "/api/regime/latest", null);
        assertThat(latest.get("status").asInt()).isEqualTo(200);
        JsonNode row = latest.at("/body/row");
        assertThat(row.isObject()).isTrue();
        assertThat(row.get("score").asInt()).isBetween(0, 100);
        assertThat(row.has("profit_score")).isTrue();
        assertThat(row.get("phase").asText())
                .isIn("ice", "ignite", "rally", "climax", "ebb", "repair");
        // /states：36 日分布
        JsonNode states = call(c, "GET", "/api/regime/states?days=60", null);
        assertThat(states.at("/body/days").asInt()).isEqualTo(DAYS.size());
        assertThat(states.at("/body/distribution").isArray()).isTrue();
        // /history：limit 截取「最近 N 天」模式 + 日期窗口模式
        JsonNode recent = call(c, "GET", "/api/regime/history?limit=5", null);
        assertThat(recent.at("/body/total").asInt()).isEqualTo(5);
        JsonNode windowed = call(c, "GET", "/api/regime/history?start=" + FIRST + "&end=" + LAST,
                null);
        assertThat(windowed.at("/body/total").asInt()).isEqualTo(DAYS.size());
        // 越界参数 400
        assertThat(call(c, "GET", "/api/regime/history?limit=0", null).get("status").asInt())
                .isEqualTo(400);
        assertThat(call(c, "GET", "/api/regime/states?days=1001", null).get("status").asInt())
                .isEqualTo(400);
    }

    private static Offset<Double> within(double value) {
        return Offset.offset(value);
    }
}
