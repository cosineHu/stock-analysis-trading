package com.cosine.stock;

import com.cosine.stock.app.ai.AnalysisReport;
import com.cosine.stock.app.ai.ReportRenderExe;
import com.cosine.stock.infrastructure.storage.report.ReportRepository;
import com.cosine.stock.domain.report.Provenance;
import com.cosine.stock.domain.report.Report;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.dao.DataIntegrityViolationException;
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
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AI 日报报告 API 流测试（票 M5-03）：V24 reports 表 + 只读端点族——
 *
 * <ul>
 *   <li><b>写入面</b>：探针报告经 {@link ReportRenderExe} 真实渲染（AnalysisReport +
 *       Provenance → HTML）后 {@link ReportRepository} 落库（票04 编排链同路径），
 *       UNIQUE(period, trade_date) 冲突 fail-closed；</li>
 *   <li><b>列表</b>：GET /api/ai/reports 分页 trade_date DESC（{items,page,size,total}，
 *       列表项不含 content_html）；参数越界 400（fail-closed）；</li>
 *   <li><b>详情</b>：GET /api/ai/reports/{id} 含 content_html + provenance 五元组
 *       （complete true/false 如实，缺一不补零）；</li>
 *   <li><b>404 面</b>：不存在 id → 404 + REPORT-NF（safe() 回显）；未登录 401。</li>
 * </ul>
 * 探针报告用后即删（@AfterAll deleteById，工单「探针删除」要求）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReportApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final String MODEL = "deepseek-ai/DeepSeek-V4-Flash";

    static final LocalDate D1 = LocalDate.of(2026, 9, 9);
    static final LocalDate D2 = LocalDate.of(2026, 9, 10);

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("report-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.data.fuyao.base-url", () -> "http://127.0.0.1:1");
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
    ReportRepository reports;

    @Autowired
    ReportRenderExe renderer;

    /** 探针报告 id（用后即删面）。 */
    final List<String> probeIds = new ArrayList<>();

    String probeComplete;    // 盘后 D1，五元组完整
    String probeIncomplete;  // 盘前 D2，五元组残缺（覆盖率/生成时间缺）
    String probeMidday;      // 午盘 D1（同日第二时段，验证 UNIQUE 粒度 + DESC 排序）

    HttpClient alice;

    @BeforeAll
    void seedAndLogin() throws Exception {
        alice = loginClient("rptview");
        probeComplete = seedReport(Report.PERIOD_CLOSE, D1, true);
        probeIncomplete = seedReport(Report.PERIOD_MORNING, D2, false);
        probeMidday = seedReport(Report.PERIOD_MIDDAY, D1, true);
    }

    @AfterAll
    void cleanupProbes() {
        for (String id : probeIds) {
            reports.deleteById(id);
        }
    }

    // ---------------- 探针种子（票04 落库链同路径：渲染 → 仓储） ----------------

    String seedReport(String period, LocalDate tradeDate, boolean completeProvenance) {
        AnalysisReport wire = new AnalysisReport(
                tradeDate.toString(),
                Report.PERIOD_LABELS.get(period),
                "四专家汇总：方向一致，无分歧点",
                new AnalysisReport.SignalDistribution("technical,specialist", "intel", "risk"),
                new AnalysisReport.Dashboard(
                        "情报面要点：" + period + " " + tradeDate,
                        "核心结论：谨慎看多",
                        "作战计划：支撑 12.5 / 压力 13.8",
                        "数据视角：量能温和放大"),
                List.of());
        Provenance provenance = completeProvenance
                ? new Provenance(0.75, "HIGH", Instant.parse("2026-09-09T15:35:00Z"), MODEL,
                        "盘面波动放大，注意仓位控制")
                : new Provenance(null, "LOW", null, MODEL, null);
        String html = renderer.render(wire, provenance);
        String id = UUID.randomUUID().toString().replace("-", "");
        reports.insert(new Report(id, period, tradeDate, "AI 多专家日报 · " + tradeDate + " "
                + Report.PERIOD_LABELS.get(period), html, provenance, null, null));
        probeIds.add(id);
        return id;
    }

    // ---------------- HTTP helpers（AbnormalApiFlowTest 同款） ----------------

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
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(call(anon, "GET", "/api/ai/reports", null).get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "GET", "/api/ai/reports/" + probeComplete, null)
                .get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void insertRejectsDuplicatePeriodTradeDate() {
        // UNIQUE(period, trade_date)：同日同时段第二份落库 fail-closed（票04 决定覆盖语义）
        assertThatThrownBy(() -> seedReport(Report.PERIOD_CLOSE, D1, true))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(3)
    void listPaginatesByTradeDateDescWithoutContentHtml() throws Exception {
        JsonNode res = call(alice, "GET", "/api/ai/reports?page=0&size=2", null);
        assertThat(res.get("status").asInt()).isEqualTo(200);
        JsonNode payload = res.get("body");
        assertThat(payload.get("total").asLong()).isEqualTo(3);
        assertThat(payload.get("page").asInt()).isEqualTo(0);
        assertThat(payload.get("size").asInt()).isEqualTo(2);
        assertThat(payload.get("items")).hasSize(2);

        // trade_date DESC，同日 id ASC：D2 盘前 → D1 两份
        JsonNode first = payload.get("items").get(0);
        assertThat(first.get("id").asText()).isEqualTo(probeIncomplete);
        assertThat(first.get("period").asText()).isEqualTo("morning");
        assertThat(first.get("period_label").asText()).isEqualTo("盘前");
        assertThat(first.get("trade_date").asText()).isEqualTo(D2.toString());
        // 列表项无 content_html（详情专属），provenance 在场（列表置信度徽标用）
        assertThat(first.has("content_html")).isFalse();
        assertThat(first.at("/provenance/complete").asBoolean()).isFalse();
        assertThat(first.at("/provenance/model").asText()).isEqualTo(MODEL);

        // 第二页：D1 两份（id ASC：complete < midday 无保证——按 id 集合断言）
        JsonNode page2 = call(alice, "GET", "/api/ai/reports?page=1&size=2", null);
        assertThat(page2.at("/body/items").size()).isEqualTo(1);
        assertThat(page2.at("/body/total").asLong()).isEqualTo(3);
        String onlyId = page2.at("/body/items/0/id").asText();
        assertThat(onlyId).isIn(probeComplete, probeMidday);

        // 参数越界 fail-closed 400（safe() 面沿袭）
        assertThat(call(alice, "GET", "/api/ai/reports?page=-1", null).get("status").asInt()).isEqualTo(400);
        assertThat(call(alice, "GET", "/api/ai/reports?size=0", null).get("status").asInt()).isEqualTo(400);
        assertThat(call(alice, "GET", "/api/ai/reports?size=101", null).get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(4)
    void detailReturnsContentHtmlAndProvenance() throws Exception {
        JsonNode res = call(alice, "GET", "/api/ai/reports/" + probeComplete, null);
        assertThat(res.get("status").asInt()).isEqualTo(200);
        JsonNode payload = res.get("body");
        assertThat(payload.get("id").asText()).isEqualTo(probeComplete);
        assertThat(payload.get("period").asText()).isEqualTo("close");
        assertThat(payload.get("period_label").asText()).isEqualTo("盘后");
        assertThat(payload.get("trade_date").asText()).isEqualTo(D1.toString());
        assertThat(payload.get("title").asText()).contains("2026-09-09");

        // content_html = Thymeleaf 渲染结果（标题/四段/五元组横幅关键段）
        String html = payload.get("content_html").asText();
        assertThat(html).contains("AI 多专家日报");
        assertThat(html).contains("情报面");
        assertThat(html).contains("核心结论");
        assertThat(html).contains("作战计划");
        assertThat(html).contains("数据视角");
        assertThat(html).contains("75%");
        assertThat(html).contains(MODEL);
        // 五元组完整 → 无披露警示
        assertThat(html).doesNotContain("披露不完整");

        // provenance 五元组逐键（complete=true）
        assertThat(payload.at("/provenance/data_coverage").asDouble()).isEqualTo(0.75);
        assertThat(payload.at("/provenance/confidence").asText()).isEqualTo("HIGH");
        assertThat(payload.at("/provenance/generated_at").asText()).isEqualTo("2026-09-09T15:35:00Z");
        assertThat(payload.at("/provenance/model").asText()).isEqualTo(MODEL);
        assertThat(payload.at("/provenance/risk_notice").asText()).isEqualTo("盘面波动放大，注意仓位控制");
        assertThat(payload.at("/provenance/complete").asBoolean()).isTrue();
    }

    @Test
    @Order(5)
    void incompleteProvenanceStaysUnfilled() throws Exception {
        // 残缺五元组如实残缺（null 透传），渲染面占位「（缺失）」+ 披露不完整——不静默补零
        JsonNode res = call(alice, "GET", "/api/ai/reports/" + probeIncomplete, null);
        assertThat(res.get("status").asInt()).isEqualTo(200);
        JsonNode payload = res.get("body");
        assertThat(payload.at("/provenance/data_coverage").isNull()).isTrue();
        assertThat(payload.at("/provenance/generated_at").isNull()).isTrue();
        assertThat(payload.at("/provenance/risk_notice").isNull()).isTrue();
        assertThat(payload.at("/provenance/complete").asBoolean()).isFalse();
        String html = payload.get("content_html").asText();
        assertThat(html).contains("披露不完整");
        assertThat(html).contains("（缺失）");
    }

    @Test
    @Order(6)
    void unknownReportIdIsNotFoundWithSafeEcho() throws Exception {
        String bogus = "no-such-report!@#";
        JsonNode res = call(alice, "GET", "/api/ai/reports/" + java.net.URLEncoder
                .encode(bogus, java.nio.charset.StandardCharsets.UTF_8), null);
        assertThat(res.get("status").asInt()).isEqualTo(404);
        assertThat(res.at("/body/errCode").asText()).isEqualTo("REPORT-NF");
        // safe() 回显：白名单字符过滤（!@# 被滤除，字母与连字符保留）
        assertThat(res.at("/body/detail").asText()).isEqualTo("报告不存在: no-such-report");
    }
}
