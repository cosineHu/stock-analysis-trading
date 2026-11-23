package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 三类 AI 报告存档的 kind 路由 + owner 隔离 + 财务表空态 FlowTest。
 *
 * <p>覆盖动机（M89，acceptance-coverage 实测）：{@code AiReportStore} 一个类扛
 * 三类报告（FINANCIAL/STOCK/MARKET_RECAP，只差文件名/上限/id 前缀），但此前
 * 只有 MARKET_RECAP 一种 kind 有 FlowTest 实证。**kind 接错是静默缺陷**——
 * 若某控制器把 {@code Kind.STOCK} 写成 {@code Kind.FINANCIAL}，报告不会报错，
 * 只会串到另一个页面去（保存成功、列表也非空，只是出现在错的标签下）。id 前缀
 * （{@code sar_} / {@code rpt_} / {@code mkr_}）是从 HTTP 面唯一能反推 kind 的
 * 可观测量，故按前缀锁路由。
 *
 * <p>四组断言：
 * <ol>
 *   <li><b>kind 路由</b>：STOCK 存档 → {@code sar_} 前缀 + 只出现在
 *       {@code /api/stock-analysis/reports}；FINANCIAL 存档 → {@code rpt_} 前缀 +
 *       只出现在 {@code /api/financials/reports}；两面互不可见（串台检测）。</li>
 *   <li><b>owner 隔离（补齐 STOCK/FINANCIAL）</b>：B 不可见 A 的存档；B 删 A 的
 *       落 404 不泄漏存在性；A 自删 200。</li>
 *   <li><b>symbol 维度</b>：STOCK kind 的 id 带 symbol 后缀（{@code idWithSymbol}），
 *       FINANCIAL 同（两者 true）、MARKET_RECAP false——存档后可回读同值。</li>
 *   <li><b>财务三表空态</b>：{@code metrics}/{@code balance-sheet}/{@code cash-flow}
 *       在本部署无 parquet 时回 {@code {data: []}}——空态不是错误码，前端据此显示
 *       「无数据」（ADR-0003：缺=空态，不补零不造数）。</li>
 * </ol>
 *
 * <p>双用户各持独立 {@link CookieManager}；{@code app.data.dir} 用 {@code @TempDir}
 * 隔离，避免本地文件存储面跨测试运行累积（M78 教训）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ReportsKindsFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();

    /** 独立 cookie 会话（A/B 互不可见；ANON 不带任何会话）。 */
    static HttpClient session() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager()).connectTimeout(Duration.ofSeconds(10)).build();
    }

    static final HttpClient ALICE = session();
    static final HttpClient BOB = session();
    static final HttpClient ANON = session();

    @LocalServerPort
    int port;

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path tempDir;

    @org.springframework.test.context.DynamicPropertySource
    static void isolateDataDir(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> tempDir.toString());
    }

    /** 返回 {status, body}（body 仅 JSON 时落值）。支持 GET/POST/DELETE。 */
    String call(HttpClient client, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "DELETE" -> builder.DELETE();
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String responseBody = raw.body();
        boolean json = responseBody != null
                && (responseBody.trim().startsWith("{") || responseBody.trim().startsWith("["));
        return "{\"status\":" + raw.statusCode() + ",\"body\":"
                + (json ? responseBody : "null") + "}";
    }

    JsonNode json(String raw) throws Exception {
        return JSON.readTree(raw);
    }

    void registerLogin(HttpClient client, String username) throws Exception {
        assertThat(json(call(client, "POST", "/api/auth/register",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}"))
                .get("status").asInt()).isEqualTo(200);
        assertThat(json(call(client, "POST", "/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"secret123\"}"))
                .get("status").asInt()).isEqualTo(200);
    }

    /** 列表里是否出现某段正文（at 必须带 /body 前缀——顶层只有 status/body 两键）。 */
    boolean listContains(JsonNode response, String needle) {
        return response.at("/body/reports").toString().contains(needle);
    }

    @Test
    void kindsRouteToTheirOwnStoreAndLists() throws Exception {
        registerLogin(ALICE, "rk_alice");

        // ── STOCK kind：sar_ 前缀（idWithSymbol=true → 带 symbol 后缀）──
        JsonNode stock = json(call(ALICE, "POST", "/api/stock-analysis/reports",
                "{\"symbol\":\"600519.SH\",\"as_of\":\"2026-11-21\",\"content\":\"个股研报A\"}"));
        assertThat(stock.get("status").asInt()).isEqualTo(200);
        String stockId = stock.at("/body/report/id").asText();
        assertThat(stockId).as("STOCK kind 的 id 前缀必须是 sar_（接错 Kind 会落到别的前缀）")
                .startsWith("sar_").contains("600519.SH");

        // ── FINANCIAL kind：rpt_ 前缀 ──
        JsonNode fin = json(call(ALICE, "POST", "/api/financials/reports",
                "{\"symbol\":\"600519.SH\",\"content\":\"财务解读A\"}"));
        assertThat(fin.get("status").asInt()).isEqualTo(200);
        String finId = fin.at("/body/report/id").asText();
        assertThat(finId).as("FINANCIAL kind 的 id 前缀必须是 rpt_")
                .startsWith("rpt_").contains("600519.SH");

        // ── 串台检测：两面各自只看得到自己 kind 的存档 ──
        JsonNode stockList = json(call(ALICE, "GET", "/api/stock-analysis/reports", null));
        assertThat(listContains(stockList, "个股研报A")).as("STOCK 面应见自己的存档").isTrue();
        assertThat(listContains(stockList, "财务解读A"))
                .as("STOCK 面不得见 FINANCIAL 存档——串台即 Kind 接错").isFalse();

        JsonNode finList = json(call(ALICE, "GET", "/api/financials/reports", null));
        assertThat(listContains(finList, "财务解读A")).as("FINANCIAL 面应见自己的存档").isTrue();
        assertThat(listContains(finList, "个股研报A"))
                .as("FINANCIAL 面不得见 STOCK 存档").isFalse();

        // 落盘文件名也得对（两类各写各的文件，读的是同一目录不同文件）
        assertThat(tempDir.resolve("user_data").resolve("ai_stock_reports.json")).exists();
        assertThat(tempDir.resolve("user_data").resolve("ai_reports.json")).exists();

        // 清理本测试写入的条目（本地文件存储面，探针用后即清）
        assertThat(json(call(ALICE, "DELETE", "/api/stock-analysis/reports/" + stockId, null))
                .get("status").asInt()).isEqualTo(200);
        assertThat(json(call(ALICE, "DELETE", "/api/financials/reports/" + finId, null))
                .get("status").asInt()).isEqualTo(200);
    }

    @Test
    void ownerIsolationForStockAndFinancialKinds() throws Exception {
        registerLogin(ALICE, "rk_alice2");
        registerLogin(BOB, "rk_bob2");

        // A 在两类面各存一条；客户端伪造 owner 被服务端权威覆盖
        JsonNode stock = json(call(ALICE, "POST", "/api/stock-analysis/reports",
                "{\"symbol\":\"000001.SZ\",\"content\":\"A的个股研报\",\"owner\":\"伪造\"}"));
        assertThat(stock.get("status").asInt()).isEqualTo(200);
        String stockId = stock.at("/body/report/id").asText();
        assertThat(stock.at("/body/report/owner").asText())
                .as("STOCK 面 owner 服务端权威").isEqualTo("rk_alice2");

        JsonNode fin = json(call(ALICE, "POST", "/api/financials/reports",
                "{\"symbol\":\"000001.SZ\",\"content\":\"A的财务解读\",\"owner\":\"伪造\"}"));
        assertThat(fin.get("status").asInt()).isEqualTo(200);
        String finId = fin.at("/body/report/id").asText();
        assertThat(fin.at("/body/report/owner").asText())
                .as("FINANCIAL 面 owner 服务端权威").isEqualTo("rk_alice2");

        // B 两类面都看不到 A 的存档
        assertThat(listContains(json(call(BOB, "GET", "/api/stock-analysis/reports", null)), "A的个股研报"))
                .as("B 不得见 A 的个股研报").isFalse();
        assertThat(listContains(json(call(BOB, "GET", "/api/financials/reports", null)), "A的财务解读"))
                .as("B 不得见 A 的财务解读").isFalse();
        // A 自己都看得见
        assertThat(listContains(json(call(ALICE, "GET", "/api/stock-analysis/reports", null)), "A的个股研报")).isTrue();
        assertThat(listContains(json(call(ALICE, "GET", "/api/financials/reports", null)), "A的财务解读")).isTrue();

        // B 删 A 的 → 404（不泄漏存在性）；A 的条目仍在
        assertThat(json(call(BOB, "DELETE", "/api/stock-analysis/reports/" + stockId, null))
                .get("status").asInt()).isEqualTo(404);
        assertThat(json(call(BOB, "DELETE", "/api/financials/reports/" + finId, null))
                .get("status").asInt()).isEqualTo(404);
        assertThat(listContains(json(call(ALICE, "GET", "/api/stock-analysis/reports", null)), "A的个股研报")).isTrue();
        assertThat(listContains(json(call(ALICE, "GET", "/api/financials/reports", null)), "A的财务解读")).isTrue();

        // A 自删 → 200；再查已空
        assertThat(json(call(ALICE, "DELETE", "/api/stock-analysis/reports/" + stockId, null))
                .get("status").asInt()).isEqualTo(200);
        assertThat(json(call(ALICE, "DELETE", "/api/financials/reports/" + finId, null))
                .get("status").asInt()).isEqualTo(200);
        assertThat(listContains(json(call(ALICE, "GET", "/api/stock-analysis/reports", null)), "A的个股研报")).isFalse();
        assertThat(listContains(json(call(ALICE, "GET", "/api/financials/reports", null)), "A的财务解读")).isFalse();
    }

    /**
     * 匿名游客面：三类报告列表在 GET 白名单内（公共只读面），匿名必须 200 且
     * <b>看不到任何登录用户的存档</b>——不 401（否则桌面未登录页少一块），也
     * 不泄漏（匿名 viewer 名与任何真实 owner 都不同）。
     */
    @Test
    void anonymousSeesEmptyListsNotOthersReports() throws Exception {
        registerLogin(ALICE, "rk_alice3");
        JsonNode saved = json(call(ALICE, "POST", "/api/stock-analysis/reports",
                "{\"symbol\":\"600036.SH\",\"content\":\"匿名不该看见的研报\"}"));
        assertThat(saved.get("status").asInt()).isEqualTo(200);
        String id = saved.at("/body/report/id").asText();

        for (String path : new String[]{
                "/api/stock-analysis/reports", "/api/financials/reports", "/api/market-recap/reports"}) {
            JsonNode anon = json(call(ANON, "GET", path, null));
            assertThat(anon.get("status").asInt()).as("匿名 GET %s 应 200（公共读白名单）", path).isEqualTo(200);
            assertThat(anon.at("/body/reports").isArray()).as("%s 匿名响应须含 reports 数组", path).isTrue();
            assertThat(listContains(anon, "匿名不该看见的研报"))
                    .as("匿名不得见登录用户存档（%s）", path).isFalse();
        }

        // 匿名写面必须 401（白名单只放 GET）
        assertThat(json(call(ANON, "POST", "/api/stock-analysis/reports",
                "{\"symbol\":\"600036.SH\",\"content\":\"x\"}")).get("status").asInt())
                .as("匿名 POST 报告须 401").isEqualTo(401);

        assertThat(json(call(ALICE, "DELETE", "/api/stock-analysis/reports/" + id, null))
                .get("status").asInt()).isEqualTo(200);
    }

    /**
     * 财务三表空态：本部署无 {@code financials/{table}/part.parquet} 时回
     * {@code {data: []}}——空数组是空态不是错误（ADR-0003 缺=空态；不补零、
     * 不造 false）。三端点共用同一 private 读取链，逐个锁形状。
     */
    @Test
    void financialTablesReturnEmptyDataNotError() throws Exception {
        registerLogin(ALICE, "rk_alice4");
        for (String table : new String[]{"metrics", "balance-sheet", "cash-flow"}) {
            JsonNode resp = json(call(ALICE, "GET", "/api/financials/" + table + "?symbol=600519.SH", null));
            assertThat(resp.get("status").asInt()).as("GET /api/financials/%s 须 200", table).isEqualTo(200);
            assertThat(resp.at("/body/data").isArray())
                    .as("%s 无本地表时须回 data:[]（空态），不得 500 或 null", table).isTrue();
            assertThat(resp.at("/body/data").size()).as("%s 空态数组长度 0", table).isZero();
        }
    }
}
