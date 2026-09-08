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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票 M4-05）：/api/factors 三端点 HTTP 端到端（api-contract §2.8 因子节）。
 * 种子 7 标的 × 36 交易日 enriched → GET /api/factors（77 目录 + 热度族 2 动态
 * 注册（票 M4-08）= 79 条 + 64/15 降级标注 + asset_type 过滤/非法 400）、
 * POST /api/factors/validate（OK 形状 + E001 结构化错误 + 空公式 400）、
 * POST /api/factors/trial（rank(close) 真算 IC 摘要形状 + days 越界 400 +
 * 编译失败 400 + 降级依赖 E013 fail-closed 400）。未登录 401。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FactorsApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("factors-s1-data");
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

    static final List<LocalDate> DAYS = tradingDays();
    static final LocalDate LAST = DAYS.get(DAYS.size() - 1);

    HttpClient bob;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        bob = loginClient("fctrbob");
    }

    static List<LocalDate> tradingDays() {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = LocalDate.of(2026, 6, 1);
        while (days.size() < 36) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    void seedEnriched() {
        record Seed(String symbol, int presentDays, java.util.function.DoubleUnaryOperator closeAt) {
        }
        List<Seed> seeds = List.of(
                new Seed("000002.SZ", DAYS.size(), i -> 8.0 + i * 0.02),
                new Seed("300001.SZ", DAYS.size(), i -> 15.0 + i * 0.05),
                new Seed("600003.SH", DAYS.size(), i -> 40.0 + i * 0.3),
                new Seed("000005.SZ", DAYS.size(), i -> 1.0 + i * 0.01),
                new Seed("600001.SH", DAYS.size(), i -> 10.0 + (i >= 34 ? (i - 33) * 1.1 : 0)),
                new Seed("000001.SZ", DAYS.size(), i -> 20.0),
                new Seed("600002.SH", 30, i -> 10.0 + i * 0.05));
        for (Seed seed : seeds) {
            List<EnrichedRow> rows = new ArrayList<>();
            for (int i = 1; i <= seed.presentDays(); i++) {
                LocalDate date = DAYS.get(i - 1);
                double close = seed.closeAt().applyAsDouble(i);
                KlineRow raw = new KlineRow(seed.symbol(), date, close * 0.995, close * 1.01,
                        close * 0.99, close, 1_000_000.0 + i * 1000.0, 5e8 + i * 1e5);
                rows.add(EnrichedRow.builder(raw, raw)
                        .streaks(new LimitStreak(0, 0))
                        .build());
            }
            enrichedRepository.upsert(rows);
        }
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

    JsonNode callGet(String path) throws Exception {
        return callGet(bob, path);
    }

    JsonNode callPost(String path, String jsonBody) throws Exception {
        return callPost(bob, path, jsonBody);
    }

    private static JsonNode wrap(HttpResponse<String> raw) throws java.io.IOException {
        String body = raw.body() == null || raw.body().isEmpty() ? "null" : raw.body();
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + body + "}");
    }

    JsonNode call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        return "POST".equals(method) ? callPost(client, path, jsonBody) : callGet(client, path);
    }

    JsonNode item(JsonNode factorsBody, String id) {
        for (JsonNode f : factorsBody.at("/body/factors")) {
            if (id.equals(f.get("id").asText())) {
                return f;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 用例

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        assertThat(callGet(client(), "/api/factors").get("status").asInt()).isEqualTo(401);
        assertThat(callPost(client(), "/api/factors/validate", "{\"formula\":\"close\"}")
                .get("status").asInt()).isEqualTo(401);
        assertThat(callPost(client(), "/api/factors/trial", "{\"formula\":\"close\"}")
                .get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void catalogListsWithCoverageTiers() throws Exception {
        JsonNode resp = callGet("/api/factors");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode factors = resp.at("/body/factors");
        // 77 builtin（目录顺序不重排）+ 热度族 2 动态注册（票 M4-08，尾部追加）
        assertThat(factors.size()).isEqualTo(79);
        assertThat(factors.get(77).get("id").asText()).isEqualTo("heat_rank_level");
        assertThat(factors.get(78).get("id").asText()).isEqualTo("heat_rank_change");

        // 目录顺序 = FACTOR_COLUMNS 历史（首元素锚点 + 前缀）
        assertThat(factors.get(0).get("id").asText()).isEqualTo("momentum_5d");
        // TSP api 契约字段形状
        JsonNode first = factors.get(0);
        assertThat(first.get("kind").asText()).isEqualTo("base");
        assertThat(first.get("formula").asText()).isEqualTo("5个交易日累计收益率");
        assertThat(first.get("asset_types").size()).isEqualTo(2);
        JsonNode ma20 = item(resp, "ma20_bias");
        assertThat(ma20.get("kind").asText()).isEqualTo("virtual");
        assertThat(ma20.get("dependencies").size()).isEqualTo(2);
        JsonNode pb = item(resp, "pb_latest");
        assertThat(pb.get("pit").asBoolean()).isTrue();
        assertThat(pb.get("asset_types").size()).isEqualTo(1);

        // 降级标注: 64 available / 15 degraded（turnover 系 6 + 财务 PIT 7 + 热度族 2）
        int available = 0;
        Set<String> degradedIds = new HashSet<>();
        for (JsonNode f : factors) {
            if (f.get("available").asBoolean()) {
                available++;
                assertThat(f.get("missing_dependencies").size()).isZero();
            } else {
                degradedIds.add(f.get("id").asText());
            }
        }
        assertThat(available).isEqualTo(64);
        assertThat(degradedIds).containsExactlyInAnyOrder(
                "turnover_rate", "turnover_ratio_5d", "turnover_z_60d",
                "log_float_mv", "turnover_mean_20d", "turnover_std_20d",
                "pb_latest", "roe_latest", "gross_margin_latest", "net_margin_latest",
                "revenue_yoy_latest", "net_income_yoy_latest", "debt_ratio_latest",
                "heat_rank_level", "heat_rank_change");
        // 降级根因列透出
        assertThat(item(resp, "turnover_rate").get("missing_dependencies").get(0).asText())
                .isEqualTo("turnover_rate");
        assertThat(item(resp, "log_float_mv").get("missing_dependencies").get(0).asText())
                .isEqualTo("turnover_rate");
        // 热度族降级根因 = 快照累积列（票 M4-08；fuyao 数据面就绪后自动点亮）
        assertThat(item(resp, "heat_rank_level").get("group").asText()).isEqualTo("热度");
        assertThat(item(resp, "heat_rank_level").get("missing_dependencies").get(0).asText())
                .isEqualTo("heat_rank");
    }

    @Test
    @Order(3)
    void catalogAssetTypeFilter() throws Exception {
        JsonNode etf = callGet("/api/factors?asset_type=etf");
        assertThat(etf.get("status").asInt()).isEqualTo(200);
        // 79 − 财务 7 − 热度 2（仅股票；A 股热度数据面无 etf）
        assertThat(etf.at("/body/factors").size()).isEqualTo(70);
        JsonNode stock = callGet("/api/factors?asset_type=stock");
        assertThat(stock.at("/body/factors").size()).isEqualTo(79);
        // 非法资产类型 → 400 (fail-closed, 不静默回退全量)
        assertThat(callGet("/api/factors?asset_type=index").get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(4)
    void validateReturnsStructuredPayload() throws Exception {
        JsonNode ok = callPost("/api/factors/validate",
                "{\"formula\":\"rank(-ts_sum(change_pct, 5))\"}");
        assertThat(ok.get("status").asInt()).isEqualTo(200);
        assertThat(ok.at("/body/ok").asBoolean()).isTrue();
        assertThat(ok.at("/body/errors").size()).isZero();
        assertThat(ok.at("/body/dependencies/0").asText()).isEqualTo("change_pct");
        assertThat(ok.at("/body/warmup_bars").asInt()).isEqualTo(6);
        assertThat(ok.at("/body/cross_sectional").asBoolean()).isTrue();

        // 结构化错误码可编程判别
        JsonNode bad = callPost("/api/factors/validate", "{\"formula\":\"clos + 1\"}");
        assertThat(bad.get("status").asInt()).isEqualTo(200);
        assertThat(bad.at("/body/ok").asBoolean()).isFalse();
        assertThat(bad.at("/body/errors/0/code").asText()).isEqualTo("E001");
        assertThat(bad.at("/body/errors/0/position/offset").asInt()).isZero();

        // 窗口纪律编译期拦截（E005 未来函数）
        JsonNode future = callPost("/api/factors/validate", "{\"formula\":\"ts_delay(close, -5)\"}");
        assertThat(future.at("/body/errors/0/code").asText()).isEqualTo("E005");

        // 引用注册因子：依赖展开 + 物化提示
        JsonNode ref = callPost("/api/factors/validate", "{\"formula\":\"close + ma20_bias\"}");
        assertThat(ref.at("/body/referenced_factors/0").asText()).isEqualTo("ma20_bias");
        assertThat(ref.at("/body/dependencies").size()).isEqualTo(2);

        // 空公式/超长 → 400
        assertThat(callPost("/api/factors/validate", "{\"formula\":\"\"}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(callPost("/api/factors/validate", "{\"other\":\"close\"}")
                .get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(5)
    void trialComputesIcSummary() throws Exception {
        JsonNode resp = callPost("/api/factors/trial",
                "{\"formula\":\"rank(close)\",\"days\":40}");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/ok").asBoolean())
                .as("trial 响应: %s", resp)
                .isTrue();
        int nDates = resp.at("/body/n_dates").asInt();
        assertThat(nDates).isGreaterThan(0);
        double icMean = resp.at("/body/ic_mean").asDouble();
        assertThat(icMean).isBetween(-1.0, 1.0);
        assertThat(resp.at("/body/null_ratio").isNull() || resp.at("/body").has("null_ratio")).isTrue();
        assertThat(resp.at("/body").has("ir")).isTrue();
        assertThat(resp.at("/body").has("ic_win_rate")).isTrue();
        assertThat(resp.at("/body").has("ic_mean")).isTrue();
        assertThat(resp.at("/body/ic_series").size()).isEqualTo(nDates);
        JsonNode firstPoint = resp.at("/body/ic_series").get(0);
        assertThat(firstPoint.has("date")).isTrue();
        assertThat(firstPoint.has("ic")).isTrue();
        assertThat(firstPoint.get("n_symbols").asInt()).isGreaterThanOrEqualTo(2);
    }

    @Test
    @Order(6)
    void trialRejectsInvalidRequests() throws Exception {
        // 编译失败 → 400 结构化错误
        JsonNode bad = callPost("/api/factors/trial", "{\"formula\":\"clos + 1\"}");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        assertThat(bad.at("/body/errors/0/code").asText()).isEqualTo("E001");
        // days 越界 → 400（TSP pydantic [20,120] 同界）
        assertThat(callPost("/api/factors/trial", "{\"formula\":\"close\",\"days\":10}")
                .get("status").asInt()).isEqualTo(400);
        // asset_type 非法 → 400
        assertThat(callPost("/api/factors/trial", "{\"formula\":\"close\",\"asset_type\":\"index\"}")
                .get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(7)
    void trialFailsClosedOnDegradedDependencies() throws Exception {
        // turnover_rate 未接线 → E013 fail-closed（值恒 null 不冒充，缺失列透出）
        JsonNode turnover = callPost("/api/factors/trial",
                "{\"formula\":\"turnover_rate * 2\"}");
        assertThat(turnover.get("status").asInt()).isEqualTo(400);
        assertThat(turnover.at("/body/errors/0/code").asText()).isEqualTo("E013");
        assertThat(turnover.at("/body/errors/0/detail/missing/0").asText())
                .isEqualTo("turnover_rate");

        // 财务 PIT 因子同样缺列 fail-closed
        JsonNode financial = callPost("/api/factors/trial", "{\"formula\":\"pb_latest + 1\"}");
        assertThat(financial.get("status").asInt()).isEqualTo(400);
        assertThat(financial.at("/body/errors/0/code").asText()).isEqualTo("E013");

        // 热度因子（票 M4-08）：fuyao 数据面未就绪（heat_rank 列未注入）→ E013
        // fail-closed——降级点亮：值恒 null 不冒充，缺失根因列如实透出
        JsonNode heat = callPost("/api/factors/trial", "{\"formula\":\"heat_rank_level\"}");
        assertThat(heat.get("status").asInt()).isEqualTo(400);
        assertThat(heat.at("/body/errors/0/code").asText()).isEqualTo("E013");
        assertThat(heat.at("/body/errors/0/detail/missing/0").asText()).isEqualTo("heat_rank");
    }

    @Test
    @Order(8)
    void trialEvaluatesReferencedVirtualFactor() throws Exception {
        // 引用注册 virtual 因子（物化路径）→ 正常出 IC
        JsonNode resp = callPost("/api/factors/trial", "{\"formula\":\"ma5_bias\"}");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/ok").asBoolean())
                .as("trial 响应: %s", resp)
                .isTrue();
        assertThat(resp.at("/body/n_dates").asInt()).isGreaterThan(0);
        assertThat(resp.at("/body/ic_mean").asDouble()).isBetween(-1.0, 1.0);
    }
}
