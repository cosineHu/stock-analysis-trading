package com.cosine.stock;

import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 事件日历 HTTP 面（票 M8-01）：未登录 401、契约形状（窗口规则 id 稳定 +
 * manual 录入→日历可见→详情）、非 ADMIN 录入 EVT-403、参数非法 EVT-001、
 * 风向标缺失态如实（available=false）。TradingCalendar/FuyaoClient 以
 * @Primary 桩替换（hermetic；交易日历固定 2026 周一至周五）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventApiFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("events-m8-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("FUYAO_API_KEY", () -> "test-key");   // 让 benchmark_today 走到桩 client（返回 empty→窗口外语义）
    }

    @TestConfiguration
    static class Stubs {
        /** 2026 年周一至周五为交易日（窗口回推精确可控）。 */
        @Bean
        @Primary
        TradingCalendar stubCalendar() {
            Set<LocalDate> days = java.util.stream.Stream.iterate(LocalDate.of(2026, 1, 1),
                            d -> d.plusDays(1)).limit(365)
                    .filter(d -> d.getDayOfWeek().getValue() <= 5)
                    .collect(java.util.stream.Collectors.toSet());
            return () -> java.util.Optional.of(days);
        }

        /** 风向标桩：当日无数据（窗口外语义）。 */
        @Bean
        @Primary
        FuyaoClient stubFuyao() {
            return new FuyaoClient(null, null) {
                @Override
                public java.util.Optional<com.fasterxml.jackson.databind.JsonNode> shortTermBenchmark(String apiKey) {
                    return java.util.Optional.empty();
                }
            };
        }

        /** 东财预约披露桩：固定一行已披露（不触真实公网）。 */
        @Bean
        @Primary
        com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient stubEastmoney() {
            return new com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient("http://stub") {
                @Override
                public java.util.List<com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient.AppointRow> appointDisclosure(String reportDate, int maxRows) {
                    return java.util.List.of(new com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient.AppointRow("002998", "优彩资源", "002998.SZ",
                            "2026年 半年报", "2026-07-16", "2026-07-16", true, "深交所主板", "化学纤维"));
                }
            };
        }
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

    static HttpClient admin;
    static HttpClient plain;

    @BeforeAll
    void loginUsers() throws Exception {
        admin = Api.loginClient(port, "event_admin");     // 首个注册用户自动 ADMIN
        plain = Api.loginClient(port, "event_plain");
    }

    /**
     * 用户体系 v2 契约反转：日历 GET 为公共只读面（匿名 200），写面（POST/analyze）
     * 仍认证——401 断言只保留在写路径（docs/user-system.md 公共矩阵）。
     */
    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET", "/api/events/calendar").get("status").asInt())
                .isEqualTo(200);
        assertThat(Api.call(port, anon, "POST", "/api/events",
                "{\"title\":\"x\",\"date\":\"2026-09-17\"}").get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void calendarContractShapeWithRuleWindows() throws Exception {
        JsonNode resp = Api.call(port, admin, "GET",
                "/api/events/calendar?start=2026-08-01&end=2026-11-30");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/window/start").asText()).isEqualTo("2026-08-01");
        JsonNode events = resp.at("/body/events");
        assertThat(events.isArray()).isTrue();
        JsonNode ids = events;
        boolean hasQ3 = false;
        for (JsonNode e : ids) {
            if ("ew-2026-10".equals(e.get("id").asText())) {
                hasQ3 = true;
                assertThat(e.get("kind").asText()).isEqualTo("earnings_window");
                assertThat(e.get("source").asText()).isEqualTo("rule");
                assertThat(e.get("end").asText()).isEqualTo("2026-10-31");
            }
        }
        assertThat(hasQ3).as("三季报窗口在列").isTrue();
        JsonNode bench = resp.at("/body/benchmark_today");
        assertThat(bench.get("available").asBoolean()).isFalse();
        assertThat(bench.get("note").asText()).contains("竞价窗口外");
    }

    @Test
    @Order(3)
    void manualEventRequiresAdminAndShowsInCalendar() throws Exception {
        // 非 ADMIN → EVT-403（C4 归一：403 语义，原 400 为未登记缺省）
        JsonNode forbidden = Api.call(port, plain, "POST", "/api/events",
                "{\"title\":\"非管理员录入\",\"date\":\"2026-09-17\"}");
        assertThat(forbidden.get("status").asInt()).isEqualTo(403);
        assertThat(forbidden.at("/body/errCode").asText()).isEqualTo("EVT-403");

        // 参数非法
        JsonNode badDate = Api.call(port, admin, "POST", "/api/events",
                "{\"title\":\"x\",\"date\":\"20260917\"}");
        assertThat(badDate.at("/body/errCode").asText()).isEqualTo("EVT-001");

        // ADMIN 录入
        JsonNode created = Api.call(port, admin, "POST", "/api/events",
                "{\"title\":\"FOMC 议息\",\"date\":\"2026-09-17\",\"scope\":\"美联储\",\"note\":\"以官方公布为准\"}");
        assertThat(created.get("status").asInt()).isEqualTo(200);
        String id = created.at("/body/id").asText();
        assertThat(id).startsWith("manual-");

        // 日历可见
        JsonNode calendar = Api.call(port, admin, "GET",
                "/api/events/calendar?start=2026-09-01&end=2026-09-30");
        boolean seen = false;
        for (JsonNode e : calendar.at("/body/events")) {
            if (id.equals(e.get("id").asText())) {
                seen = true;
                assertThat(e.get("title").asText()).isEqualTo("FOMC 议息");
                assertThat(e.get("source").asText()).isEqualTo("manual");
            }
        }
        assertThat(seen).as("手工事件出现在日历").isTrue();

        // 详情
        JsonNode detail = Api.call(port, admin, "GET", "/api/events/" + id);
        assertThat(detail.at("/body/event/title").asText()).isEqualTo("FOMC 议息");
        assertThat(detail.at("/body/analysis").isNull()).isTrue();
    }

    @Test
    @Order(4)
    void earningsContractShapeFromStub() throws Exception {
        JsonNode resp = Api.call(port, admin, "GET", "/api/events/earnings?date=2026-07-16");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/degraded").asBoolean()).isFalse();
        assertThat(resp.at("/body/items").size()).isEqualTo(1);
        assertThat(resp.at("/body/items/0/symbol").asText()).isEqualTo("002998");
        assertThat(resp.at("/body/items/0/is_published").asBoolean()).isTrue();
    }

    @Test
    @Order(5)
    void analyzeFailsClosedWithoutLlm() throws Exception {
        // 测试环境无 AI_* 变量 → model bean 缺席 → analyze fail-closed 400（引导报错）
        String key = System.getenv("AI_API_KEY");
        org.junit.jupiter.api.Assumptions.assumeTrue(key == null || key.isBlank(),
                "AI_API_KEY 已配置，跳过未配置分支");
        JsonNode resp = Api.call(port, admin, "POST", "/api/events/ew-2026-10/analyze");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("EVT-LLM");   // C4 归一：事件域自有码
        assertThat(resp.at("/body/detail").asText()).contains("AI_API_KEY");
    }

    @Test
    @Order(6)
    void detailNotFound() throws Exception {
        JsonNode resp = Api.call(port, admin, "GET", "/api/events/no-such-event");
        assertThat(resp.get("status").asInt()).isEqualTo(404);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("EVT-NF");
    }
}
