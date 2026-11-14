package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票12）：盘中实时链路端到端（WireMock 喂上游）。
 * 注册登录 → 订阅 GET /api/intraday/stream → 轮询任务从 WireMock 拉快照 →
 * 收到 quotes_updated 推送；心跳保活、未登录 401、单用户连接上限 429、
 * 断线重连后可恢复订阅、分钟K批量端点契约形状 + prefer_local 落盘回读。
 * 全部 assertTimeoutPreemptively 约束，失败不悬挂。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RealtimeSseFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final WireMockServer TICKFLOW = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("realtime-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static {
        TICKFLOW.start();
        // POST /v1/quotes：SDK quotes.get_by_symbols 契约（票12 轮询快照源）
        TICKFLOW.stubFor(post(urlPathEqualTo("/v1/quotes"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":["
                                + "{\"symbol\":\"600519.SH\",\"name\":\"贵州茅台\",\"last_price\":1501.2,"
                                + "\"prev_close\":1475.5,\"open\":1480.0,\"high\":1510.5,\"low\":1477.1,"
                                + "\"volume\":51383.0,\"amount\":7682100000.0,\"timestamp\":1767576660000}]}")));
        // GET /v1/klines/batch period=1m：分钟K上游
        TICKFLOW.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":{\"600519.SH\":{"
                                + "\"timestamp\":[1767576660000,1767576720000],"
                                + "\"open\":[null,1488.0],\"high\":[1487.0,1490.0],\"low\":[1485.0,1487.0],"
                                + "\"close\":[1486.0,1489.0],\"volume\":[1200.0,980.0],\"amount\":[1789.0,null]}}}")));
    }

    @AfterAll
    static void stopUpstream() {
        TICKFLOW.stop();
    }

    @DynamicPropertySource
    static void upstreamAndRealtimeProps(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.tickflow.base-url", TICKFLOW::baseUrl);
        registry.add("app.data.tickflow.tier", () -> "pro");
        registry.add("app.poll.interval-sec", () -> "1");
        registry.add("app.poll.trading-hours-gate", () -> "false");   // 测试环境模拟“盘中”
        registry.add("app.realtime.heartbeat-sec", () -> "1");
        registry.add("app.realtime.max-connections-per-user", () -> "2");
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

    // ---------------- HTTP helpers ----------------

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    String uri(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    HttpClient loginClient() throws Exception {
        return loginClient("rtuser" + (++userSeq));
    }

    HttpClient loginClient(String username) throws Exception {
        HttpClient c = client();
        call(c, "POST", "/api/auth/register",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}");
        Resp login = call(c, "POST", "/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}");
        if (login.status() != 200) {
            throw new IllegalStateException("login failed: " + login.status() + " " + login.body());
        }
        return c;
    }

    int userSeq;

    record Resp(int status, JsonNode body) {
    }

    Resp call(HttpClient c, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(uri(path)))
                .header("Content-Type", "application/json");
        b = "POST".equals(method)
                ? b.POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody))
                : b.GET();
        HttpResponse<String> raw = c.send(b.build(), BodyHandlers.ofString());
        return new Resp(raw.statusCode(), raw.body() == null || raw.body().isEmpty()
                ? null : JSON.readTree(raw.body()));
    }

    /** 逐行收集的 SSE 订阅者（ofInputStream + 后台读线程）。 */
    static final class LineCollector {
        final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
        volatile InputStream body;
        volatile Thread reader;

        void startReading(InputStream stream) {
            this.body = stream;
            Thread t = new Thread(() -> {
                try (InputStream in = stream;
                     BufferedReader r = new BufferedReader(
                             new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        lines.add(line);
                    }
                } catch (IOException ignored) {
                    // 服务端断开/取消：读线程退出
                }
            }, "sse-reader");
            t.setDaemon(true);
            t.start();
            this.reader = t;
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

        /** 拉行直到 predicate 命中；超时 fail（失败不悬挂）。 */
        String awaitLine(Predicate<String> predicate, Duration timeout)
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
            throw new AssertionError("expected SSE line not received within " + timeout
                    + "; buffered=" + seen);
        }
    }

    record SseConnect(int status, LineCollector body) {
    }

    /** 打开 SSE 连接（响应头即回：ofInputStream 的 future 在 headers 到达即完成）。 */
    SseConnect openStream(HttpClient c) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(uri("/api/intraday/stream")))
                    .header("Accept", "text/event-stream")
                    .GET().build();
            HttpResponse<InputStream> response = c.sendAsync(
                            request, BodyHandlers.ofInputStream())
                    .orTimeout(10, TimeUnit.SECONDS).join();
            LineCollector collector = new LineCollector();
            if (response.statusCode() == 200) {
                collector.startReading(response.body());
            } else {
                try {
                    response.body().close();
                } catch (IOException ignored) {
                }
            }
            return new SseConnect(response.statusCode(), collector);
        } catch (RuntimeException e) {
            throw e;
        }
    }

    // ---------------- AC ----------------

    @Test
    @Order(1)
    @Timeout(30)
    void unauthenticatedSseHandshakeRejected401() {
        SseConnect connect = openStream(client());
        assertThat(connect.status()).isEqualTo(401);
    }

    @Test
    @Order(2)
    @Timeout(60)
    void s1EndToEndQuotesUpdatedPushedFromPoller() throws Exception {
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(45), () -> {
            HttpClient c = loginClient();
            SseConnect connect = openStream(c);
            try {
                assertThat(connect.status()).isEqualTo(200);
                // 轮询(1s) → WireMock 快照 → 广播 quotes_updated
                connect.body().awaitLine(l -> l.contains("event:quotes_updated"), Duration.ofSeconds(20));
                // 心跳间隔可配（1s）：注释行保活
                connect.body().awaitLine(l -> l.contains(":heartbeat") || l.contains(": heartbeat"),
                        Duration.ofSeconds(10));
            } finally {
                connect.body().cancel();
            }
        });
    }

    @Test
    @Order(3)
    @Timeout(30)
    void perUserConnectionCapRejectsWith429() throws Exception {
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            HttpClient c = loginClient();
            SseConnect first = openStream(c);
            SseConnect second = openStream(c);
            try {
                assertThat(first.status()).isEqualTo(200);
                assertThat(second.status()).isEqualTo(200);
                // 上限 2：第 3 条新连接被拒（429）
                SseConnect third = openStream(c);
                assertThat(third.status()).isEqualTo(429);
            } finally {
                first.body().cancel();
                second.body().cancel();
            }
        });
    }

    @Test
    @Order(4)
    @Timeout(30)
    void reconnectAfterDisconnectResumesSubscription() throws Exception {
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            HttpClient c = loginClient();
            SseConnect first = openStream(c);
            assertThat(first.status()).isEqualTo(200);
            // 断开（订阅取消 → 服务端注销配额）
            first.body().cancel();
            Thread.sleep(1500);   // 等心跳发现断连并注销服务端配额
            // 重连：新连接正常握手并恢复接收（服务端无残留连接/配额泄漏）
            SseConnect reconnect = openStream(c);
            assertThat(reconnect.status()).isEqualTo(200);
            reconnect.body().awaitLine(l -> l.contains(":connected") || l.contains(": connected")
                            || l.contains("event:quotes_updated") || l.contains(":heartbeat"),
                    Duration.ofSeconds(20));
            reconnect.body().cancel();
        });
    }

    @Test
    @Order(5)
    @Timeout(30)
    void intradayStatusAndRefreshShape() throws Exception {
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            HttpClient c = loginClient();
            Resp refresh = call(c, "POST", "/api/intraday/refresh", null);
            assertThat(refresh.status()).isEqualTo(200);
            assertThat(refresh.body().path("status").asText()).isEqualTo("ok");

            Resp status = call(c, "GET", "/api/intraday/status", null);
            assertThat(status.status()).isEqualTo(200);
            // api-contract §2.3 形状：enabled/running/interval_s/symbol_count/quote_age_ms/
            // is_trading_hours/last_fetch_ms
            assertThat(status.body().path("enabled").asBoolean()).isTrue();
            assertThat(status.body().path("running").asBoolean()).isTrue();
            assertThat(status.body().path("interval_s").asInt()).isEqualTo(1);
            assertThat(status.body().path("symbol_count").asInt()).isEqualTo(2);
            assertThat(status.body().has("quote_age_ms")).isTrue();
            assertThat(status.body().has("is_trading_hours")).isTrue();
            assertThat(status.body().path("last_fetch_ms").isNumber()).isTrue();
        });
    }

    @Test
    @Order(6)
    @Timeout(30)
    void minuteBatchContractShapeAndPreferLocal() throws Exception {
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            HttpClient c = loginClient();
            Resp resp = call(c, "POST", "/api/kline/minute-batch",
                    "{\"symbols\":[\"600519.SH\"],\"date\":\"2026-01-05\"}");
            assertThat(resp.status()).isEqualTo(200);
            JsonNode rows = resp.body().path("data").path("600519.SH");
            assertThat(rows.size()).isEqualTo(2);
            // MinuteKlineRow 契约形状
            assertThat(rows.get(0).path("datetime").asText()).isEqualTo("2026-01-05 09:31");
            assertThat(rows.get(0).path("open").isNull()).isTrue();     // null 未披露不补零
            assertThat(rows.get(0).path("close").asDouble()).isEqualTo(1486.0);
            assertThat(rows.get(1).path("amount").isNull()).isTrue();
            assertThat(resp.body().path("full_minute_local").asBoolean()).isFalse();
            int upstreamCallsAfterFirst = TICKFLOW.findAll(
                    getRequestedFor(urlPathEqualTo("/v1/klines/batch"))).size();

            // since 增量：只回 >= since 的行
            Resp incremental = call(c, "POST", "/api/kline/minute-batch",
                    "{\"symbols\":[\"600519.SH\"],\"date\":\"2026-01-05\",\"since\":\"2026-01-05 09:32\"}");
            assertThat(incremental.body().path("data").path("600519.SH").size()).isEqualTo(1);
            assertThat(incremental.body().path("data").path("600519.SH").get(0)
                    .path("datetime").asText()).isEqualTo("2026-01-05 09:32");
            assertThat(incremental.body().path("incremental").asBoolean()).isTrue();
            int upstreamCallsAfterIncremental = TICKFLOW.findAll(
                    getRequestedFor(urlPathEqualTo("/v1/klines/batch"))).size();

            // prefer_local：命中本地 Parquet，不再回源
            Resp local = call(c, "POST", "/api/kline/minute-batch",
                    "{\"symbols\":[\"600519.SH\"],\"date\":\"2026-01-05\",\"prefer_local\":true}");
            assertThat(local.body().path("full_minute_local").asBoolean()).isTrue();
            assertThat(local.body().path("data").path("600519.SH").size()).isEqualTo(2);
            assertThat(TICKFLOW.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch"))))
                    .hasSize(upstreamCallsAfterIncremental);
        });
    }
}
