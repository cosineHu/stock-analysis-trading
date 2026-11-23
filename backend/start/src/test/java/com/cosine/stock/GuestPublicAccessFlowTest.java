package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 用户体系 v2（docs/user-system.md）：公共只读市场面 + 注册策略披露。
 *
 * <p>游客（零 cookie）视角：公共 GET 面 200（空库 zero-shape 亦然）；用户级面
 * 与写面 401（anyRequest.authenticated 语义不松动）；/api/auth/status 暴露
 * registration 策略供前端渲染注册入口。注册全链已由 AuthFlowTest 覆盖，此处
 * 只测策略披露与 CLOSED 拒绝（properties 覆盖）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = {"app.auth.registration-strategy=OPEN",
        "logging.level.org.springframework.security=DEBUG"})
class GuestPublicAccessFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();

    /** 壳探针标记（M34 /m 裸入口用例；temp dist 唯一内容）。 */
    static final String SHELL_MARKER = "<!-- guest-shell-probe -->";

    static final Path shellDist;

    static {
        try {
            shellDist = Files.createTempDirectory("guest-mobile-dist");
            Files.writeString(shellDist.resolve("index.html"),
                    "<!DOCTYPE html><html><body>pwa" + SHELL_MARKER + "</body></html>");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void mobileDist(DynamicPropertyRegistry registry) {
        registry.add("app.mobile.dist-dir", () -> shellDist.toAbsolutePath().toString());
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    /** 零 cookie client = 游客（独立 cookie jar，天然无会话）。 */
    HttpClient guest() {
        CookieHandler.setDefault(new CookieManager());   // JDK 默认全局 handler 隔离
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    HttpResponse<String> get(HttpClient client, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    /** 浏览器导航形态（Accept: text/html）——SPA fallback 只在该协商路径生效。 */
    HttpResponse<String> getHtml(HttpClient client, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Accept", "text/html,application/xhtml+xml")
                .GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void statusExposesRegistrationStrategyForUiEntry() throws Exception {
        HttpResponse<String> res = get(guest(), "/api/auth/status");
        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(res.body());
        assertThat(body.get("configured").asBoolean()).isFalse();
        assertThat(body.get("authenticated").asBoolean()).isFalse();
        assertThat(body.get("registration").asText()).isEqualTo("OPEN");
    }

    /**
     * M33：GET /health 存活探针（api-contract §2.2 FastAPI 形状，注意 URL 无
     * /api 前缀——vendor api.ts health() 与 WebSecurityConfig 白名单均按 /health；
     * acceptance-coverage 的 form-1 锚点正则已放宽兼容非 /api 路径）。
     * 裸 JSON 三键，无 COLA 信封。用 Api.call 形态让覆盖脚本能收锚点。
     */
    @Test
    void healthProbeReturnsFastApiShapeForGuests() throws Exception {
        JsonNode resp = Api.call(port, HttpClient.newBuilder().build(), "GET", "/health");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("status").asText()).isEqualTo("ok");
        assertThat(body.get("version").asText()).isEqualTo("0.1.0-m1");
        assertThat(body.get("mode").asText()).isEqualTo("local");
        assertThat(body.size()).isEqualTo(3);
    }

    /**
     * M34：移动端壳裸入口 /m 与 /m/（生产活体撞出：/m/** 的 PathPattern 尾斜杠
     * 敏感不匹配 /m/，且资源 handler 无目录 index 语义——forward 控制器 + 白名单
     * 三形态后两入口都应匿名 200 且返回壳标记）。
     */
    @Test
    void mobileShellBareEntryServesIndexForBothSlashForms() throws Exception {
        // callRaw 字面量形态让覆盖脚本收锚点（M41：/m 此前因 helper+变量形态
        // 零锚点，加上 Api.call 会把壳 HTML 当 JSON 解析，故走原样响应形态）
        HttpResponse<String> anchor = Api.callRaw(port, guest(), "GET", "/m");
        assertThat(anchor.statusCode()).isEqualTo(200);
        assertThat(anchor.body()).contains(SHELL_MARKER);
        for (String path : new String[] {"/m", "/m/"}) {
            HttpResponse<String> res = get(guest(), path);
            assertThat(res.statusCode()).as("guest GET %s", path).isEqualTo(200);
            assertThat(res.body()).as("guest GET %s body", path).contains(SHELL_MARKER);
        }
    }

    /**
     * M35：深链语义按「请求方形态」钉死（票 08 MobileSpaFallbackFilter 的
     * Accept 分界 + M35 的 /error 白名单净变化）：
     * <ul>
     *   <li>文档导航（Accept: text/html）到站内路由 → filter forward 壳页；</li>
     *   <li>脚本/fetch 形态（无 Accept，如 curl/资产加载）→ 不回退，
     *       <b>404 如实</b>——/error 放行后匿名 404 不再被
     *       anyRequest().authenticated() 拦成 401（M35 前语义）；</li>
     *   <li>带扩展名的真资源缺失同上 404（零编造——不把资源缺失伪装成路由）。</li>
     * </ul>
     */
    @Test
    void mobileDeepLinkSemanticsFollowRequestShape() throws Exception {
        // 文档导航 → 壳（前端 router 接管）
        for (String path : new String[] {"/m/fund", "/m/daily", "/m/stock-detail"}) {
            HttpResponse<String> res = getHtml(guest(), path);
            assertThat(res.statusCode()).as("guest deep link %s", path).isEqualTo(200);
            assertThat(res.body()).as("guest deep link %s body", path).contains(SHELL_MARKER);
        }
        // 无 Accept（脚本/fetch/curl 形态）→ 404 如实（M35 /error 白名单的净变化：
        // 此前匿名会被 ERROR dispatch 上的 anyRequest 拦成 401）
        assertThat(get(guest(), "/m/fund").statusCode())
                .as("non-navigate /m miss is honest 404, not 401").isEqualTo(404);
        // 带扩展名 = 真资源请求：404 如实
        assertThat(get(guest(), "/m/assets/ghost.9a8b7c.js").statusCode())
                .as("missing asset stays 404").isEqualTo(404);
        // /api 面（匿名下 security 先拒 401——认证面语义不因 /error 放行而变）
        assertThat(get(guest(), "/api/nothing-here").statusCode())
                .as("api anonymous miss stays auth-walled").isEqualTo(401);
    }

    @Test
    void guestReadsPublicMarketSurfaceAnonymously() throws Exception {
        // 空库 zero-shape 亦须 200（口径与 OverviewMarketFlowTest 一致）；
        // heatmap/fund/events 为 fuyao 密钥链公共降级（resolveForPublic）回归位
        for (String path : new String[] {
                "/api/overview/market",
                "/api/knowledge/entries",
                "/api/ai/reports",
                // M89：三类 AI 报告列表同在白名单（桌面未登录也画这一块）；
                // 匿名 viewer 与任何真实 owner 不同 → 只回空数组不泄漏
                "/api/stock-analysis/reports",
                "/api/financials/reports",
                "/api/market-recap/reports",
                "/api/regime/coverage",
                "/api/data/status",
                "/api/ext-data",
                "/api/heatmap/sectors?tag=industry",
                "/api/fund/profile?code=159915.SZ",
                "/api/events/calendar",
                "/api/futures/if-brief",
        }) {
            HttpResponse<String> res = get(guest(), path);
            assertThat(res.statusCode()).as("guest GET %s", path).isEqualTo(200);
        }
    }

    @Test
    void guestIsRejectedFromUserScopedAndWriteSurface() throws Exception {
        for (String path : new String[] {
                "/api/watchlist",
                "/api/settings",
                "/api/pipeline/jobs",
                "/api/monitor-rules",
        }) {
            HttpResponse<String> res = get(guest(), path);
            assertThat(res.statusCode()).as("guest GET %s", path).isEqualTo(401);
        }
        // 公共路径上的写面不放行（仅 GET 集 permitAll）
        HttpResponse<String> fetch = post(guest(), "/api/ext-data/presets/ext_gn_ths/fetch", "");
        assertThat(fetch.statusCode()).as("guest POST fetch").isEqualTo(401);
    }
}
