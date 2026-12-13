package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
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
 * S1（票 M4-03）：backtest 端点族 HTTP/SSE 端到端（api-contract §2.8 + TSP
 * api/backtest.py 语义对齐）。
 *
 * <p>种子：36 交易日 × 3 标的 enriched（1 连板序列股驱动 consecutive_limit_ups
 * 信号 / 2 普通标的）。断言面：
 * <ol>
 *   <li>未登录 401（SSE 连接级鉴权）；</li>
 *   <li>/status 形状（available + quota/panel_cache 面板）；</li>
 *   <li>连接前 4xx 预检：坏 params JSON 400 {detail}、signal_next_minute 需先开
 *       minute_fill 400；minute_fill=true 的 Pro+ 闸在任务线程 → 200 + error 事件、
 *       regime_filter 400（数据面未接入 fail-closed）；</li>
 *   <li>SSE 全流程：run → progress（day/total/date/equity，day 单调）→ done
 *       （StrategyBacktestResult 形状全键）；</li>
 *   <li>断线重连：同参同用户二次 stream 回放 progress 历史 + 同一 run_id 终态
 *       （job 复用 + 结果留存）；</li>
 *   <li>cancel 契约：运行中任务 cancel ok:true → 终态 error「回测已取消」
 *       （重连可取）；未知/已完成任务 ok:false；</li>
 *   <li>跨用户隔离：他用户同参 stream 是新任务（不同 run_id）、cancel 拒绝；</li>
 *   <li>/run 基础回测与策略路径同引擎同口径（stats/逐笔对拍等价面）；</li>
 *   <li>配额：SYSTEM 覆盖 quota.backtest.daily=1 → 第 2 个任务 429 {detail}、
 *       /status 可见；</li>
 *   <li>optimize/walkforward 族翻真（§四十三-2）：preview 真形、stream 预检 400、cancel {ok:false}、
 *       candidates 空形。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BacktestApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("backtest-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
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

    /** ETF enriched 分表（checkpoint §三十八：回测 asset_type=etf 求值面）。 */
    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("parquetEtfEnrichedRepository")
    ParquetEnrichedRepository etfEnrichedRepository;

    @Autowired
    UserConfigValueRepository userConfigValues;

    static final List<LocalDate> DAYS = tradingDays(LocalDate.of(2026, 6, 1), 36);
    static final LocalDate FIRST = DAYS.get(0);
    static final LocalDate LAST = DAYS.get(DAYS.size() - 1);

    static final String STREAK = "600001.SH";   // 末 3 日 1/2/3 板 → consecutive_limit_ups 信号
    static final String PLAIN = "000002.SZ";

    /** cancel 用大面板（分池 2027 年 500 交易日——装载期秒级，给 cancel 留出竞态窗）。 */
    static final String SLOW_SYMBOL = "300999.SZ";
    static final List<LocalDate> SLOW_DAYS = tradingDays(LocalDate.of(2027, 1, 4), 500);
    volatile boolean slowSeeded;

    // ---------------- HTTP/SSE helpers ----------------

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    HttpClient loginClient(String username) throws Exception {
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

    private static JsonNode wrap(HttpResponse<String> raw) throws IOException {
        String body = raw.body() == null || raw.body().isEmpty() ? "null" : raw.body();
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + body + "}");
    }

    JsonNode call(HttpClient c, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(uri(path)))
                .header("Content-Type", "application/json");
        b = "POST".equals(method)
                ? b.POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody))
                : b.GET();
        return wrap(c.send(b.build(), HttpResponse.BodyHandlers.ofString()));
    }

    String uri(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    /** 逐行 SSE 收集器（只增列表：awaitLine 非破坏检索，drain 快照全量行）。 */
    static final class LineCollector {
        final List<String> received = new ArrayList<>();
        final CountDownLatch closed = new CountDownLatch(1);
        volatile InputStream body;

        void startReading(InputStream stream) {
            this.body = stream;
            Thread t = new Thread(() -> {
                try (InputStream in = stream;
                     BufferedReader r = new BufferedReader(
                             new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        synchronized (received) {
                            received.add(line);
                        }
                    }
                } catch (IOException ignored) {
                    // 服务端断开：读线程退出
                } finally {
                    closed.countDown();
                }
            }, "sse-reader");
            t.setDaemon(true);
            t.start();
        }

        void cancel() {
            InputStream in = body;
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }

        String awaitLine(Predicate<String> predicate, Duration timeout)
                throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                synchronized (received) {
                    for (String line : received) {
                        if (predicate.test(line)) {
                            return line;
                        }
                    }
                }
                Thread.sleep(100);
            }
            List<String> snapshot;
            synchronized (received) {
                snapshot = new ArrayList<>(received);
            }
            throw new AssertionError("expected SSE line not received within " + timeout
                    + "; buffered=" + snapshot);
        }

        /** 全量行快照（到达序）。 */
        List<String> snapshotLines() {
            synchronized (received) {
                return new ArrayList<>(received);
            }
        }
    }

    record SseConnect(int status, LineCollector body, String rawBody) {
    }

    SseConnect openStream(HttpClient c, String qs) throws Exception {
        return openStream(c, qs, null);
    }

    SseConnect openStream(HttpClient c, String qs, String lastEventId) throws Exception {
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(
                        URI.create(uri("/api/backtest/strategy/stream" + qs)))
                .header("Accept", "text/event-stream");
        if (lastEventId != null) {
            requestBuilder.header("Last-Event-ID", lastEventId);
        }
        HttpRequest request = requestBuilder.GET().build();
        HttpResponse<InputStream> response = c.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        LineCollector collector = new LineCollector();
        String raw = null;
        if (response.statusCode() == 200) {
            collector.startReading(response.body());
        } else {
            try {
                raw = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
        return new SseConnect(response.statusCode(), collector, raw);
    }

    /** 已收事件的「event → data」对解析（跳过注释行）。 */
    record SseEvent(String event, String data) {
    }

    static List<SseEvent> drainEvents(LineCollector collector) {
        List<SseEvent> events = new ArrayList<>();
        String current = null;
        for (String line : collector.snapshotLines()) {
            if (line.startsWith("event:")) {
                current = line.substring("event:".length()).trim();
            } else if (line.startsWith("data:") && current != null) {
                events.add(new SseEvent(current, line.substring("data:".length()).trim()));
                current = null;
            }
        }
        return events;
    }

    /** 等 done 事件 + 其 data 行落队，再整体 drain（防 data 行滞后于 drain）。 */
    static void awaitDoneWithPayload(LineCollector collector, Duration timeout) throws InterruptedException {
        collector.awaitLine(l -> l.startsWith("event:done"), timeout);
        collector.awaitLine(l -> l.startsWith("data:"), Duration.ofSeconds(10));
    }

    // ---------------- seeds ----------------

    @BeforeAll
    void seedAndLogin() {
        seedStreakPanel();
    }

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

    void seedStreakPanel() {
        // 连板序列股（末 4 日 1/2/3/4 板，涨停日 high=close 锁板形态）+ 普通标的。
        // 4 板而非 3 板：open_t+1 右移一根后（B 组 #11 close_t 封板闸语义下对拍
        // 改 open_t+1），默认 min_boards=2 的入场仍落在倒数第 2/3 根而非末日
        //（末日入场被 liquidateAtEnd 跳过）
        seed(STREAK, DAYS.size(), i -> {
            if (i == 33) {
                return 11.0;
            }
            if (i == 34) {
                return 12.1;
            }
            if (i == 35) {
                return 13.31;
            }
            if (i == 36) {
                return 14.64;
            }
            return 10.0;
        }, i -> i >= 33 ? i - 32 : 0, 8e8);
        seed(PLAIN, DAYS.size(), i -> 8.0 + i * 0.02, i -> 0, 3e8);
    }

    void seed(String symbol, int presentDays, DoubleUnaryOperator closeAt,
              IntUnaryOperator streakUps, double amount) {
        seedInto(enrichedRepository, symbol, presentDays, closeAt, streakUps, amount);
    }

    void seedInto(ParquetEnrichedRepository repo, String symbol, int presentDays,
                  DoubleUnaryOperator closeAt, IntUnaryOperator streakUps, double amount) {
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
        repo.upsert(rows);
    }

    /** cancel 竞态窗种子：500 个独立分区（装载面秒级），只种一次。 */
    synchronized void seedSlowPanel() {
        if (slowSeeded) {
            return;
        }
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= SLOW_DAYS.size(); i++) {
            LocalDate date = SLOW_DAYS.get(i - 1);
            double close = 10.0 + i * 0.01;
            KlineRow raw = new KlineRow(SLOW_SYMBOL, date, close * 0.995, close * 1.01,
                    close * 0.99, close, 1_000_000.0, 5e8);
            rows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(0, 0))
                    .build());
            if (rows.size() == 50) {   // 分批落盘，防单列表过大
                enrichedRepository.upsert(rows);
                rows.clear();
            }
        }
        enrichedRepository.upsert(rows);
        slowSeeded = true;
    }

    // ---------------- QS 构造 ----------------

    static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** 流程主用例的查询串（consecutive_limit_ups min_boards=1 → 开仓确定；显式区间——
     * 不受 cancel 用例 2027 大面板种子挪动「最新交易日」缺省窗的影响）。 */
    static String mainQs() {
        return "?strategy_id=" + enc("consecutive_limit_ups")
                + "&symbols=" + enc(STREAK + "," + PLAIN)
                + "&matching=" + enc("open_t+1")
                + "&params=" + enc("{\"consecutive_limit_ups\":{\"min_boards\":1}}")
                + "&start=" + FIRST + "&end=" + LAST;
    }

    // ---------------- AC ----------------

    @Test
    @Order(1)
    @Timeout(30)
    void unauthenticatedStreamRejected401() throws Exception {
        SseConnect connect = openStream(client(), mainQs());
        assertThat(connect.status()).isEqualTo(401);
    }

    @Test
    @Order(2)
    @Timeout(30)
    void statusShapeExposesQuotaAndPanelCache() throws Exception {
        HttpClient c = loginClient("btstatus");
        JsonNode resp = call(c, "GET", "/api/backtest/status", null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("available").asBoolean()).isTrue();
        JsonNode quota = body.get("quota");
        assertThat(quota.get("daily_limit").asInt()).isEqualTo(10);   // V17 注册默认
        assertThat(quota.get("used_today").asInt()).isEqualTo(0);
        assertThat(quota.get("max_concurrent").asInt()).isEqualTo(2);
        assertThat(body.get("panel_cache").has("compute_count")).isTrue();
    }

    @Test
    @Order(3)
    @Timeout(30)
    void preflightRejectsBadParamsWith400Detail() throws Exception {
        HttpClient c = loginClient("btpreflight");
        // 坏 params JSON（TSP json.loads 会炸的点）
        JsonNode bad = call(c, "GET",
                "/api/backtest/strategy/stream?strategy_id=x&params=%7Bbad", null);
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        assertThat(bad.at("/body/detail").asText()).contains("JSON");
        SseConnect badCursor = openStream(c, "?strategy_id=x", "-1");
        assertThat(badCursor.status()).isEqualTo(400);
        SseConnect nonIntegerCursor = openStream(c, "?strategy_id=x", "1.0");
        assertThat(nonIntegerCursor.status()).isEqualTo(400);
        SseConnect overflowCursor = openStream(c, "?strategy_id=x", "9223372036854775808");
        assertThat(overflowCursor.status()).isEqualTo(400);
        // signal_next_minute 仅限 exit_fill 且须先开 minute_fill（参数级 400 预检）
        JsonNode trigger = call(c, "GET",
                "/api/backtest/strategy/stream?strategy_id=x&exit_fill=signal_next_minute", null);
        assertThat(trigger.get("status").asInt()).isEqualTo(400);
        assertThat(trigger.at("/body/detail").asText()).contains("分钟");
        JsonNode entryTrigger = call(c, "GET",
                "/api/backtest/strategy/stream?strategy_id=x&entry_fill=signal_next_minute", null);
        assertThat(entryTrigger.get("status").asInt()).isEqualTo(400);
        assertThat(entryTrigger.at("/body/detail").asText()).contains("entry_fill");
        // 分钟级闸门已移到任务线程（TSP SSE error 同语义）：Pro+ 门控 → 200 连接
        // + error 事件（测试环境无 tickflow 档位 → 无 kline.minute.batch 能力）
        SseConnect minute = openStream(c, "?strategy_id=x&minute_fill=true");
        assertThat(minute.status()).isEqualTo(200);
        minute.body().awaitLine(l -> l.startsWith("event:error"), Duration.ofSeconds(20));
        minute.body().cancel();
        // regime_filter 数据面未接入
        JsonNode regime = call(c, "GET",
                "/api/backtest/strategy/stream?strategy_id=x&regime_filter="
                        + enc("{\"enabled\":true}"), null);
        assertThat(regime.get("status").asInt()).isEqualTo(400);
        assertThat(regime.at("/body/detail").asText()).contains("regime");
        // 未知策略 id：连接前 200（引擎线程内 fail-closed → error 事件，TSP 同语义）
        SseConnect unknown = openStream(c, "?strategy_id=not_a_strategy");
        assertThat(unknown.status()).isEqualTo(200);
        unknown.body().awaitLine(l -> l.startsWith("event:error"), Duration.ofSeconds(20));
        assertThat(unknown.body().snapshotLines()).contains("id:1");
        unknown.body().cancel();
    }

    @Test
    @Order(4)
    @Timeout(90)
    void sseFullFlowRunProgressDone() throws Exception {
        alice = loginClient("btalice");
        SseConnect connect = openStream(alice, mainQs());
        assertThat(connect.status()).isEqualTo(200);
        connect.body().awaitLine(l -> l.startsWith("event:progress"), Duration.ofSeconds(30));
        awaitDoneWithPayload(connect.body(), Duration.ofSeconds(30));
        List<SseEvent> events = drainEvents(connect.body());

        // curl 级证据：SSE 原始事件序（data 截断）留痕到测试输出
        for (String line : connect.body().snapshotLines()) {
            System.out.println("[backtest-sse] " + (line.length() > 240
                    ? line.substring(0, 240) + "...(" + line.length() + "B)" : line));
        }

        // progress 序列：day 单调、day/total/date/equity 全键
        int lastDay = 0;
        int progressCount = 0;
        for (SseEvent event : events) {
            if ("progress".equals(event.event())) {
                JsonNode p = JSON.readTree(event.data());
                assertThat(p.has("day")).isTrue();
                assertThat(p.has("total")).isTrue();
                assertThat(p.has("date")).isTrue();
                assertThat(p.has("equity")).isTrue();
                assertThat(p.get("day").asInt()).isGreaterThan(lastDay);
                assertThat(p.get("total").asInt()).isEqualTo(DAYS.size());
                lastDay = p.get("day").asInt();
                progressCount++;
            }
        }
        assertThat(progressCount).isGreaterThanOrEqualTo(1);
        List<Long> wireIds = connect.body().snapshotLines().stream()
                .filter(line -> line.startsWith("id:"))
                .map(line -> Long.parseLong(line.substring("id:".length()).trim()))
                .toList();
        assertThat(wireIds).containsExactlyElementsOf(
                java.util.stream.LongStream.rangeClosed(1, progressCount + 1).boxed().toList());
        MAIN_TERMINAL_ID.set(wireIds.get(wireIds.size() - 1));

        // done：StrategyBacktestResult 形状全键 + 内容断言
        SseEvent done = events.stream().filter(e -> "done".equals(e.event()))
                .findFirst().orElseThrow();
        JsonNode result = JSON.readTree(done.data());
        assertThat(result.get("run_id").asText()).hasSize(10);
        assertThat(result.get("config").get("strategy_id").asText())
                .isEqualTo("consecutive_limit_ups");
        assertThat(result.get("config").get("matching").asText()).isEqualTo("open_t+1");
        assertThat(result.get("stats").get("n_trades").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(result.get("equity_curve").size()).isEqualTo(DAYS.size());
        assertThat(result.get("drawdown_curve").size()).isEqualTo(DAYS.size());
        assertThat(result.get("benchmark_curve").size()).isEqualTo(0); // 无指数数据面 fail-open
        assertThat(result.get("trades").size()).isGreaterThanOrEqualTo(1);
        JsonNode trade = result.get("trades").get(0);
        assertThat(trade.get("entry_date").asText()).isNotBlank();
        assertThat(trade.has("exit_reason")).isTrue();
        assertThat(trade.has("pnl_pct")).isTrue();
        assertThat(result.get("per_symbol_stats").size()).isGreaterThanOrEqualTo(1);
        assertThat(result.get("strategy_info").get("id").asText())
                .isEqualTo("consecutive_limit_ups");
        MAIN_RUN_ID.set(result.get("run_id").asText());
        connect.body().cancel();
    }

    static final AtomicReference<String> MAIN_RUN_ID =
            new AtomicReference<>();
    static final AtomicReference<Long> MAIN_TERMINAL_ID =
            new AtomicReference<>();

    /** 主流程用户会话（跨用例复用：重连/同参复用同一 job）。 */
    HttpClient alice;

    @Test
    @Order(5)
    @Timeout(60)
    void reconnectReplaysProgressAndSameRunId() throws Exception {
        // 断线重连：同参同用户命中既有 job → 同一 run_id 终态（progress 历史随任务留存回放）
        SseConnect reconnect = openStream(alice, mainQs());
        assertThat(reconnect.status()).isEqualTo(200);
        awaitDoneWithPayload(reconnect.body(), Duration.ofSeconds(30));
        List<SseEvent> replay = drainEvents(reconnect.body());
        SseEvent done = replay.stream().filter(e -> "done".equals(e.event()))
                .findFirst().orElseThrow();
        assertThat(JSON.readTree(done.data()).get("run_id").asText())
                .isEqualTo(MAIN_RUN_ID.get());
        reconnect.body().cancel();

        // 已消费终态的游标应空关闭，避免客户端丢弃重复终态后陷入 EOF 重试。
        String terminalCursor = MAIN_TERMINAL_ID.get().toString();
        SseConnect atTerminal = openStream(alice, mainQs(), terminalCursor);
        assertThat(atTerminal.status()).isEqualTo(200);
        assertThat(atTerminal.body().closed.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(atTerminal.body().snapshotLines())
                .noneMatch(line -> line.startsWith("event:"));

        // 超出任务实际终态 ID 的游标是无效请求，连接前返回 400。
        SseConnect pastTerminal = openStream(alice, mainQs(),
                Long.toString(MAIN_TERMINAL_ID.get() + 1));
        assertThat(pastTerminal.status()).isEqualTo(400);
    }

    @Test
    @Order(6)
    @Timeout(60)
    void strategyRunEndpointReturnsJobKeyAndStoredResult() throws Exception {
        // 同参（alice 既有已完成任务）→ run 端点复用 job 并回存结果
        JsonNode resp = call(alice, "POST", "/api/backtest/strategy/run", """
                {"strategy_id":"consecutive_limit_ups","symbols":["%s","%s"],
                 "matching":"open_t+1",
                 "params":{"consecutive_limit_ups":{"min_boards":1}},
                 "start":"%s","end":"%s"}""".formatted(STREAK, PLAIN, FIRST, LAST));
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("ok").asBoolean()).isTrue();
        assertThat(body.get("job_key").asText()).hasSize(12);
        assertThat(body.get("run_id").asText()).isEqualTo(body.get("job_key").asText());
        assertThat(body.get("status").asText()).isEqualTo("done");
        assertThat(body.get("result").get("stats").get("n_trades").asInt())
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(7)
    @Timeout(120)
    void cancelRunningJobTerminatesWithErrorTerminalState() throws Exception {
        seedSlowPanel();
        HttpClient c = loginClient("btcancel");
        String qs = "?strategy_id=" + enc("consecutive_limit_ups")
                + "&symbols=" + enc(SLOW_SYMBOL)
                + "&start=" + SLOW_DAYS.get(0)
                + "&end=" + SLOW_DAYS.get(SLOW_DAYS.size() - 1);
        SseConnect connect = openStream(c, qs);
        assertThat(connect.status()).isEqualTo(200);
        Thread.sleep(150);   // 任务在装载大面板（秒级）——运行中
        JsonNode cancel = call(c, "POST", "/api/backtest/strategy/cancel",
                "{\"qs\":\"" + qs.substring(1) + "\"}");
        assertThat(cancel.get("status").asInt()).isEqualTo(200);
        assertThat(cancel.at("/body/ok").asBoolean()).isTrue();

        // 终态可经重连取得：error「回测已取消」
        SseConnect reconnect = openStream(c, qs);
        String errorLine = reconnect.body().awaitLine(
                l -> l.startsWith("event:error"), Duration.ofSeconds(60));
        assertThat(errorLine).startsWith("event:error");
        // 读取 data 行
        String data = reconnect.body().awaitLine(l -> l.startsWith("data:"), Duration.ofSeconds(10));
        assertThat(data).contains("回测已取消");
        reconnect.body().cancel();

        // 已完成任务再 cancel → ok:false（终态拒绝）
        JsonNode cancelAgain = call(c, "POST", "/api/backtest/strategy/cancel",
                "{\"qs\":\"" + qs.substring(1) + "\"}");
        assertThat(cancelAgain.at("/body/ok").asBoolean()).isFalse();
        assertThat(cancelAgain.at("/body/message").asText()).isEqualTo("任务不存在或已完成");
    }

    @Test
    @Order(8)
    @Timeout(30)
    void cancelUnknownJobReturnsOkFalse() throws Exception {
        HttpClient c = loginClient("btcancel2");
        JsonNode resp = call(c, "POST", "/api/backtest/strategy/cancel",
                "{\"qs\":\"strategy_id=never_ran\"}");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/ok").asBoolean()).isFalse();
        assertThat(resp.at("/body/message").asText()).isEqualTo("任务不存在或已完成");
    }

    @Test
    @Order(9)
    @Timeout(90)
    void crossUserJobIsolation() throws Exception {
        // carl 用 alice 的查询串：不同 key → 新任务（不同 run_id）；cancel 他人的参数串 → 拒绝
        HttpClient carl = loginClient("btcarl");
        SseConnect connect = openStream(carl, mainQs());
        awaitDoneWithPayload(connect.body(), Duration.ofSeconds(30));
        List<SseEvent> events = drainEvents(connect.body());
        String carlRunId = JSON.readTree(events.stream()
                .filter(e -> "done".equals(e.event())).findFirst().orElseThrow().data())
                .get("run_id").asText();
        assertThat(carlRunId).isNotEqualTo(MAIN_RUN_ID.get());
        connect.body().cancel();

        // 同参再 cancel：carl 的 key 下查无此任务（alice 的任务对他不可见）
        JsonNode cancel = call(carl, "POST", "/api/backtest/strategy/cancel",
                "{\"qs\":\"" + mainQs().substring(1) + "\"}");
        assertThat(cancel.at("/body/ok").asBoolean()).isFalse();
    }

    @Test
    @Order(10)
    @Timeout(120)
    void basicRunParityWithStrategyPath() throws Exception {
        // /run（entries/exits 布尔掩码直入 matrix 引擎）与策略路径同引擎同口径对拍：
        // 同标的/同区间/同口径 open_t+1 → stats 与逐笔等价。
        // （close_t 下连板策略信号日全部收盘封板被禁买——B 组 #11 封板闸语义，
        // 对拍改用 open_t+1 保留「同引擎等价」验证目标）
        HttpClient c = loginClient("btparity");
        JsonNode runResp = call(c, "POST", "/api/backtest/run", """
                {"symbols":["%s","%s"],"entries":["consecutive_limit_ups"],
                 "exits":["consecutive_limit_ups"],"matching":"open_t+1",
                 "start":"%s","end":"%s"}""".formatted(STREAK, PLAIN, FIRST, LAST));
        assertThat(runResp.get("status").asInt()).isEqualTo(200);
        JsonNode basic = runResp.get("body");
        assertThat(basic.get("run_id").asText()).hasSize(10);
        assertThat(basic.get("stats").has("total_return")).isTrue();
        assertThat(basic.get("equity_curve").size()).isEqualTo(DAYS.size());
        assertThat(basic.get("trades").size()).isGreaterThanOrEqualTo(1);
        // B 组 #18：响应戳 daily_data_revisions（stock/etf/index 三键世代戳）
        assertThat(basic.get("daily_data_revisions").get("stock").asText()).isNotBlank();

        // 策略路径（同参同区间 open_t+1）
        String qs = "?strategy_id=" + enc("consecutive_limit_ups")
                + "&symbols=" + enc(STREAK + "," + PLAIN)
                + "&matching=" + enc("open_t+1")
                + "&start=" + FIRST + "&end=" + LAST;
        SseConnect connect = openStream(c, qs);
        awaitDoneWithPayload(connect.body(), Duration.ofSeconds(60));
        List<SseEvent> events = drainEvents(connect.body());
        JsonNode strategy = JSON.readTree(events.stream()
                .filter(e -> "done".equals(e.event())).findFirst().orElseThrow().data());
        connect.body().cancel();

        // 等价面：统计口径 + 逐笔（同引擎同编排的直接后果）
        assertThat(basic.at("/stats/n_trades").asInt())
                .isEqualTo(strategy.at("/stats/n_trades").asInt());
        assertThat(basic.at("/stats/total_return").asDouble())
                .isEqualTo(strategy.at("/stats/total_return").asDouble(), Offset.offset(1e-9));
        assertThat(basic.at("/stats/win_rate").asDouble())
                .isEqualTo(strategy.at("/stats/win_rate").asDouble());
        assertThat(basic.get("trades").size()).isEqualTo(strategy.get("trades").size());
        for (int i = 0; i < basic.get("trades").size(); i++) {
            JsonNode b = basic.get("trades").get(i);
            JsonNode s = strategy.get("trades").get(i);
            assertThat(b.get("symbol").asText()).isEqualTo(s.get("symbol").asText());
            assertThat(b.get("entry_date").asText()).isEqualTo(s.get("entry_date").asText());
            assertThat(b.get("exit_date").asText()).isEqualTo(s.get("exit_date").asText());
            assertThat(b.get("entry_price").asDouble())
                    .isEqualTo(s.get("entry_price").asDouble());
            assertThat(b.get("exit_reason").asText()).isEqualTo(s.get("exit_reason").asText());
        }
    }

    @Test
    @Order(101)
    @Timeout(60)
    void etfFaceBacktestRoutesToEtfPanelAndIndexRejected() throws Exception {
        // asset_type 校验（checkpoint §三十八）：index 无回测面 → 400 不静默落个股表
        JsonNode bad = call(alice, "POST", "/api/backtest/run", """
                {"symbols":["600001.SH"],"entries":["consecutive_limit_ups"],
                 "exits":["consecutive_limit_ups"],"matching":"open_t+1",
                 "start":"%s","end":"%s","asset_type":"index"}""".formatted(FIRST, LAST));
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        assertThat(bad.at("/body/detail").asText()).contains("asset_type");

        // etf 面：同构连板序列种 etf 分表 → asset_type=etf 回测命中（面隔离反证：
        // 该 symbol 在个股面无数据——etf 面命中即路由证据）
        String etfSymbol = "510300.SH";
        seedInto(etfEnrichedRepository, etfSymbol, DAYS.size(), i -> {
            if (i == 33) {
                return 11.0;
            }
            if (i == 34) {
                return 12.1;
            }
            if (i == 35) {
                return 13.31;
            }
            if (i == 36) {
                return 14.64;
            }
            return 10.0;
        }, i -> i >= 33 ? i - 32 : 0, 8e8);

        JsonNode etf = call(alice, "POST", "/api/backtest/run", """
                {"symbols":["%s"],"entries":["consecutive_limit_ups"],
                 "exits":["consecutive_limit_ups"],"matching":"open_t+1",
                 "start":"%s","end":"%s","asset_type":"etf"}""".formatted(etfSymbol, FIRST, LAST));
        assertThat(etf.get("status").asInt()).isEqualTo(200);
        assertThat(etf.at("/body/stats/n_trades").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(etf.at("/body/daily_data_revisions/etf").asText()).isNotBlank();
        JsonNode trade = etf.at("/body/trades/0");
        assertThat(trade.get("symbol").asText()).isEqualTo(etfSymbol);
    }

    @Test
    @Order(11)
    @Timeout(120)
    void dailyQuotaRejectsWith429AndStatusVisible() throws Exception {
        // SYSTEM 层覆盖日配额 = 1（配置链即时生效）
        userConfigValues.upsert(UserConfigValueRepository.SYSTEM_USER_ID,
                "quota.backtest.daily", "1");
        try {
            HttpClient c = loginClient("btquota");
            // 显式区间（该用例运行于 2027 大面板种子之后，缺省窗已不可依赖）
            String quotaQs = "?strategy_id=ma_golden_cross&matching=" + enc("open_t+1")
                    + "&start=" + FIRST + "&end=" + LAST;
            // 第 1 个任务（配额 1/1）
            SseConnect first = openStream(c, quotaQs);
            assertThat(first.status()).isEqualTo(200);
            awaitDoneWithPayload(first.body(), Duration.ofSeconds(60));
            first.body().cancel();
            // 第 2 个不同参任务 → 429（连接前预检 detail 形状）
            SseConnect second = openStream(c,
                    "?strategy_id=ma_death_cross&matching=" + enc("open_t+1")
                            + "&start=" + FIRST + "&end=" + LAST);
            assertThat(second.status())
                    .as("second stream status; raw=%s", second.rawBody()).isEqualTo(429);
            // /status 配额面板可见
            JsonNode status = call(c, "GET", "/api/backtest/status", null);
            assertThat(status.at("/body/quota/used_today").asInt()).isEqualTo(1);
            assertThat(status.at("/body/quota/remaining").asInt()).isEqualTo(0);
            // 已有任务的同参重连不占配额（订阅语义）
            SseConnect resubscribe = openStream(c, quotaQs);
            assertThat(resubscribe.status()).isEqualTo(200);
            awaitDoneWithPayload(resubscribe.body(), Duration.ofSeconds(30));
            resubscribe.body().cancel();
        } finally {
            userConfigValues.delete(UserConfigValueRepository.SYSTEM_USER_ID,
                    "quota.backtest.daily");
        }
    }

    @Test
    @Order(12)
    @Timeout(30)
    void optimizeFamilyServesRealContracts() throws Exception {
        HttpClient c = loginClient("btoptimize");
        // §四十三-2 翻面：optimize/walkforward 六端点 501 占位 → 真实现
        JsonNode optimize = call(c, "GET",
                "/api/backtest/optimize-robust/preview?start=2026-06-01&end=2026-09-08&k_segments=3",
                null);
        assertThat(optimize.get("status").asInt()).isEqualTo(200);
        assertThat(optimize.at("/body/k_segments").asInt()).isEqualTo(3);
        assertThat(optimize.at("/body/windows").size()).isEqualTo(3);
        JsonNode wfPreview = call(c, "GET",
                "/api/backtest/walkforward/preview?start=2026-01-01&end=2026-11-01"
                        + "&train_days=100&test_days=30&step_days=100",
                null);
        assertThat(wfPreview.get("status").asInt()).isEqualTo(200);
        assertThat(wfPreview.at("/body/n_folds").asInt()).isGreaterThanOrEqualTo(2);
        // stream 连接前预检：缺 strategy_id / param_grid → 400（不占流槽）
        JsonNode optimizeStream = call(c, "GET", "/api/backtest/optimize-robust/stream", null);
        assertThat(optimizeStream.get("status").asInt()).isEqualTo(400);
        JsonNode wf = call(c, "GET", "/api/backtest/walkforward/stream"
                + "?strategy_id=consecutive_limit_ups&objective=sortino", null);
        assertThat(wf.get("status").asInt()).isEqualTo(400);
        // cancel 未知 job_key → {ok:false, message}（前端置失败态同款容错）
        JsonNode optimizeCancel = call(c, "POST", "/api/backtest/optimize-robust/cancel",
                "{\"job_key\":\"x\"}");
        assertThat(optimizeCancel.at("/body/ok").asBoolean()).isFalse();
        JsonNode wfCancel = call(c, "POST", "/api/backtest/walkforward/cancel",
                "{\"job_key\":\"x\"}");
        assertThat(wfCancel.at("/body/ok").asBoolean()).isFalse();
        // 上游新增按 run_id 证据端点（本仓无版本记录面 → 诚实 404）
        JsonNode runEvidence = call(c, "GET", "/api/backtest/strategy/runs/abc123/evidence", null);
        assertThat(runEvidence.get("status").asInt()).isEqualTo(404);
        JsonNode candidates = call(c, "GET", "/api/backtest/candidates", null);
        assertThat(candidates.get("status").asInt()).isEqualTo(200);
        assertThat(candidates.at("/body/items").size()).isEqualTo(0);
    }

    // ── M142：entry_filters / overlay / csg_ ext_ 回测评估面端到端 ── */

    /** 基础回测（consecutive_limit_ups，open_t+1）；entryFilters 为 null = 不带。 */
    private JsonNode basicRun(HttpClient c, String entryFilters) throws Exception {
        String body = """
                {"symbols":["%s","%s"],"entries":["consecutive_limit_ups"],
                 "exits":["consecutive_limit_ups"],"matching":"open_t+1",
                 "start":"%s","end":"%s"%s}""".formatted(STREAK, PLAIN, FIRST, LAST,
                entryFilters == null ? "" : ",\"entry_filters\":" + entryFilters);
        JsonNode resp = call(c, "POST", "/api/backtest/run", body);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        return resp.get("body");
    }

    @Test
    @Order(13)
    @Timeout(600)
    void extEntryFiltersOverlayAndCsgEndToEnd() throws Exception {
        String table = "bt_ext_e2e";
        String column = "ext_bt_ext_e2e_净流入";
        HttpClient c = loginClient("btexte2e");

        // 0) 清场（重跑幂等）
        call(c, "DELETE", "/api/ext-data/" + table, null);
        call(c, "DELETE", "/api/ext-data/bt_mkt_e2e", null);
        call(c, "DELETE", "/api/custom-signals/bt-ext-csg", null);

        // 1) 建个股级时序表（中文列 + string 板块列）
        assertThat(call(c, "POST", "/api/ext-data", """
                {"id":"%s","label":"回测净流入","mode":"timeseries",
                 "fields":[{"name":"净流入","dtype":"float"},
                           {"name":"板块","dtype":"string"}]}
                """.formatted(table)).get("status").asInt()).isEqualTo(200);

        // 2) 全 36 日分区：STREAK=100（命中）/ PLAIN=1（不命中）；板块归属区分
        for (LocalDate day : DAYS) {
            JsonNode ingest = call(c, "POST", "/api/ext-data/" + table + "/ingest", """
                    {"rows":[{"symbol":"%s","净流入":100.0,"板块":"半导体"},
                             {"symbol":"%s","净流入":1.0,"板块":"消费"}],
                     "date":"%s"}
                    """.formatted(STREAK, PLAIN, day));
            assertThat(ingest.get("status").asInt()).isEqualTo(200);
        }

        // 3) 基线（无 entry_filters）→ n_trades ≥ 1
        int baselineTrades = basicRun(c, null).at("/stats/n_trades").asInt();
        assertThat(baselineTrades).isGreaterThanOrEqualTo(1);

        // 4) 放行规则（STREAK 100 > 50）→ 与基线同笔数 + config 自述回显
        JsonNode passed = basicRun(c, """
                {"stocks":[{"table_id":"%s","field":"净流入","op":">","value":"50"}]}
                """.formatted(table));
        assertThat(passed.at("/stats/n_trades").asInt()).isEqualTo(baselineTrades);
        assertThat(passed.at("/config/entry_filters/stocks/0/table_id").asText()).isEqualTo(table);

        // 5) 否决规则（恒假阈值）→ 0 笔（门只裁 entry 候选，语义 = Stage 2.5 同族）
        JsonNode vetoed = basicRun(c, """
                {"stocks":[{"table_id":"%s","field":"净流入","op":">","value":"999999"}]}
                """.formatted(table));
        assertThat(vetoed.at("/stats/n_trades").asInt()).isZero();

        // 6) 字符串通道 contains（概念归属筛选）→ STREAK 板块命中 → 基线同笔数
        JsonNode contains = basicRun(c, """
                {"stocks":[{"table_id":"%s","field":"板块","op":"contains","value":"导体"}]}
                """.formatted(table));
        assertThat(contains.at("/stats/n_trades").asInt()).isEqualTo(baselineTrades);

        // 7) 市场级通道 loud：市场级表无分区 → 400 +「缺少」（上游 covered 判定同语义）
        assertThat(call(c, "POST", "/api/ext-data", """
                {"id":"bt_mkt_e2e","label":"回测北向","mode":"timeseries","market_level":true,
                 "fields":[{"name":"净买入","dtype":"float"}]}
                """).get("status").asInt()).isEqualTo(200);
        JsonNode marketMissing = call(c, "POST", "/api/backtest/run", """
                {"symbols":["%s","%s"],"entries":["consecutive_limit_ups"],
                 "exits":["consecutive_limit_ups"],"matching":"open_t+1",
                 "start":"%s","end":"%s",
                 "entry_filters":{"market":[{"table_id":"bt_mkt_e2e","field":"净买入",
                                            "op":">=","value":"1"}]}}
                """.formatted(STREAK, PLAIN, FIRST, LAST));
        assertThat(marketMissing.get("status").asInt()).isEqualTo(400);
        // 市场级表在区间内零分区 → 上游 frame.is_empty() 同文案（loud，不静默全 false）
        assertThat(marketMissing.get("body").toString())
                .contains("在回测区间内没有历史数据");

        // 8) 结构校验 400：坏 op（连接前预检约定）
        JsonNode badOp = call(c, "POST", "/api/backtest/run", """
                {"symbols":["%s"],"entries":["consecutive_limit_ups"],
                 "entry_filters":{"stocks":[{"table_id":"%s","field":"净流入",
                                            "op":"≈","value":"1"}]}}
                """.formatted(STREAK, table));
        assertThat(badOp.get("status").asInt()).isEqualTo(400);

        // 9) 未知表 400（装门期语义校验 loud——静默 NaN 等于悄悄放宽条件）
        JsonNode ghost = basicRun(c, """
                {"stocks":[{"table_id":"ghost_ts","field":"净流入","op":">","value":"1"}]}
                """);
        assertThat(ghost.get("status").asInt()).isEqualTo(400);
        assertThat(ghost.get("body").toString()).contains("不可用");

        // 10) csg_ 定义引用 ext_ 列：白名单扩展（校验域=求值域同扩）→ 回测评估真命中
        assertThat(call(c, "POST", "/api/custom-signals", """
                {"id":"bt-ext-csg","name":"扩列回测信号","kind":"entry","enabled":true,
                 "conditions":[{"left":"%s","op":">","right":"50"}]}
                """.formatted(column)).get("status").asInt()).isEqualTo(200);
        JsonNode csgRun = call(c, "POST", "/api/backtest/run", """
                {"symbols":["%s","%s"],"entries":["csg_bt-ext-csg"],
                 "exits":[],"matching":"open_t+1","start":"%s","end":"%s"}
                """.formatted(STREAK, PLAIN, FIRST, LAST));
        assertThat(csgRun.get("status").asInt()).isEqualTo(200);
        assertThat(csgRun.at("/body/stats/n_trades").asInt()).isGreaterThanOrEqualTo(1);

        // 11) 清场（下次重跑幂等 + 不污染他测）
        call(c, "DELETE", "/api/ext-data/" + table, null);
        call(c, "DELETE", "/api/ext-data/bt_mkt_e2e", null);
        call(c, "DELETE", "/api/custom-signals/bt-ext-csg", null);
    }
}
