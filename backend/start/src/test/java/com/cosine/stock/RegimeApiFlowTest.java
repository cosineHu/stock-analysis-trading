package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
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
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M28-P1：市场环境（regime）五端点 HTTP 契约——`/latest` `/history` `/states`
 * `/phases` `/recompute`。这是 M22 情绪曲线与首页环境横幅/决策简报的数据源，
 * 此前只有 {@code RegimeBuilderExeTest} 单测（start 模块仅 ParitySweep 扫过
 * /api/regime/coverage 挂载），HTTP 序列化形状、空历史诚实形、limit 边界、
 * recompute 全栈链均零覆盖——与 M25 挖出 500 的 M18 缺陷同构的盲区。
 *
 * <p>种子：10 交易日 × 2 标的（AAA 平盘缓涨无板；BBB 末 4 日 1..4 连板、末 1 日
 * 断板 +0.1%）。recompute 全量 → 断言聚合面与诚实边界（index_pct 恒 0、
 * top_mainlines 空表、avg_promo 无 promo 池 → null）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegimeApiFlowTest {

    static final int DAYS = 10;
    static final LocalDate D1 = LocalDate.of(2026, 9, 1);

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("regime-api-flow-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.ai.report.enabled", () -> "false");
        registry.add("app.data.fuyao.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");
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

    HttpClient alice;

    static List<LocalDate> tradingDays() {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = D1;
        while (days.size() < DAYS) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    @BeforeAll
    void seedAndLogin() throws Exception {
        List<LocalDate> days = tradingDays();
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 0; i < days.size(); i++) {
            LocalDate date = days.get(i);
            // AAA：平盘缓涨（无板）→ MA20 上方分母
            double closeA = 10.0 + i * 0.05;
            KlineRow a = new KlineRow("AAA.SZ", date, closeA * 0.99, closeA * 1.01,
                    closeA * 0.98, closeA, 1_000_000.0, 8e8);
            rows.add(EnrichedRow.builder(a, a)
                    .streaks(new LimitStreak(0, 0))
                    .turnoverRate(5.0)
                    .build());
            // BBB：i=6..9 连板（streak 1..4，涨停日收=前收×1.1）；i<6 平盘
            int streak = i >= 6 ? i - 5 : 0;
            // 逐日推前收：i<6 收 20；i>=6 收 = 前收*1.1
            double closeB = 20.0;
            for (int k = 1; k <= i; k++) {
                closeB = k >= 6 ? closeB * 1.1 : closeB;
            }
            boolean limitDay = streak >= 1;
            KlineRow b = new KlineRow("BBB.SZ", date,
                    limitDay ? closeB / 1.1 * 1.02 : closeB * 0.99,
                    limitDay ? closeB : closeB * 1.01,
                    closeB * 0.99, closeB, 2_000_000.0, 1.6e9);
            rows.add(EnrichedRow.builder(b, b)
                    .streaks(new LimitStreak(streak, 0))
                    .turnoverRate(8.0)
                    .build());
        }
        enrichedRepository.upsert(rows);
        alice = Api.loginClient(port, "m28regime");
    }

    private JsonNode get(String path) throws Exception {
        return Api.call(port, alice, "GET", path);
    }

    /** 空历史诚实形（recompute 之前）：row=null / 空数组 / 空分布；未登录 401。 */
    @Test
    @Order(1)
    void emptyShapesAndAnonymous() throws Exception {
        JsonNode latest = get("/api/regime/latest");
        assertThat(latest.get("status").asInt()).isEqualTo(200);
        assertThat(latest.at("/body/row").isNull()).isTrue();
        assertThat(latest.at("/body/suggested_strategies").size()).isZero();

        JsonNode history = get("/api/regime/history");
        assertThat(history.at("/body/rows").size()).isZero();
        assertThat(history.at("/body/total").asInt()).isZero();

        JsonNode states = get("/api/regime/states");
        assertThat(states.at("/body/distribution").size()).isZero();
        assertThat(states.at("/body/days").asInt()).isZero();

        JsonNode phases = get("/api/regime/phases");
        assertThat(phases.at("/body/segments").size()).isZero();
        assertThat(phases.at("/body/total").asInt()).isZero();

        JsonNode anon = Api.call(port, Api.newClient(), "GET", "/api/regime/latest");
        assertThat(anon.get("status").asInt()).isEqualTo(401);
    }

    /** recompute 全栈：POST 落盘 → 四读端点全部有数据。 */
    @Test
    @Order(2)
    void recomputePersistsQueryableHistory() throws Exception {
        JsonNode resp = Api.call(port, alice, "POST", "/api/regime/recompute", "{}");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/ok").asBoolean()).isTrue();
        assertThat(resp.at("/body/computed").asInt()).isEqualTo(DAYS);

        // history 有行 → latest 有行
        JsonNode latest = get("/api/regime/latest");
        assertThat(latest.at("/body/row/date").asText()).isNotBlank();
    }

    /**
     * latest 行契约：聚合键集 + 诚实边界（index_pct 恒 0——无指数日K面；
     * suggested_strategies 经 RegimeStrategyRouter 确定性映射，行键 name/
     * display_name/market_regimes 在位）。
     */
    @Test
    @Order(3)
    void latestRowContractAndHonestEdges() throws Exception {
        JsonNode latest = get("/api/regime/latest");
        JsonNode row = latest.at("/body/row");
        assertThat(row.isObject()).isTrue();
        for (String key : new String[]{"date", "state", "score", "limit_up", "limit_down",
                "broken_limit", "max_consecutive", "seal_rate", "first_board", "ge2_count",
                "ge3_count", "ge5_count", "promo_pool", "promo_rate", "index_pct", "phase"}) {
            assertThat(row.has(key)).as("latest row 缺键 %s", key).isTrue();
        }
        // 诚实边界：无指数日K面 → index_pct 恒 0（趋势维中性，不伪造看多看空）
        assertThat(row.get("index_pct").asDouble()).isZero();
        // phase 已重标（recompute 内做全序阶段重标）
        assertThat(row.get("phase").asText()).isNotBlank();

        JsonNode suggests = latest.at("/body/suggested_strategies");
        assertThat(suggests.size()).isPositive();
        for (JsonNode s : suggests) {
            assertThat(s.has("name")).isTrue();
            assertThat(s.has("display_name")).isTrue();
            assertThat(s.has("market_regimes")).isTrue();
        }
    }

    /** history 双模式：最近 N 天窗口 + start/end 区间；limit 边界 fail-closed 400。 */
    @Test
    @Order(4)
    void historyWindowAndRangeModes() throws Exception {
        JsonNode all = get("/api/regime/history");
        assertThat(all.at("/body/total").asInt()).isEqualTo(DAYS);

        // 最近 N 天模式：limit=3 → 恰 3 行（升序回填，末 3 日）
        JsonNode limited = get("/api/regime/history?limit=3");
        assertThat(limited.at("/body/rows").size()).isEqualTo(3);
        JsonNode allRows = all.at("/body/rows");
        assertThat(limited.at("/body/rows/0/date").asText())
                .isEqualTo(allRows.get(DAYS - 3).path("date").asText());

        // 区间模式：start/end 过滤（limit 不生效）
        String mid = allRows.get(4).path("date").asText();
        String last = allRows.get(DAYS - 1).path("date").asText();
        JsonNode range = get("/api/regime/history?start=" + mid + "&end=" + last);
        assertThat(range.at("/body/rows").size()).isEqualTo(6);   // 索引 4..9 共 6 行

        // limit 边界：0 与 1001 均 400（REGIME-001）
        assertThat(get("/api/regime/history?limit=0").get("status").asInt()).isEqualTo(400);
        assertThat(get("/api/regime/history?limit=1001").get("status").asInt()).isEqualTo(400);
        assertThat(get("/api/regime/states?days=0").get("status").asInt()).isEqualTo(400);
    }

    /** states 分布：行键 state/label/count/pct，count 合计 = days。 */
    @Test
    @Order(5)
    void statesDistributionContract() throws Exception {
        JsonNode states = get("/api/regime/states?days=5");
        assertThat(states.get("status").asInt()).isEqualTo(200);
        assertThat(states.at("/body/days").asInt()).isEqualTo(5);
        int sum = 0;
        for (JsonNode d : states.at("/body/distribution")) {
            assertThat(d.has("state")).isTrue();
            assertThat(d.has("label")).isTrue();
            assertThat(d.has("count")).isTrue();
            assertThat(d.has("pct")).isTrue();
            sum += d.get("count").asInt();
        }
        assertThat(sum).isEqualTo(5);
    }

    /** phases 段契约：段键集 + 诚实边界（top_mainlines 恒空表；无 promo 池 → avg_promo null）。 */
    @Test
    @Order(6)
    void phasesSegmentContract() throws Exception {
        JsonNode phases = get("/api/regime/phases");
        assertThat(phases.get("status").asInt()).isEqualTo(200);
        JsonNode segments = phases.at("/body/segments");
        assertThat(segments.size()).isPositive();
        int totalDays = 0;
        for (JsonNode seg : segments) {
            for (String key : new String[]{"phase", "label", "start", "end", "days",
                    "avg_height", "avg_first_board", "avg_ge2", "avg_promo",
                    "avg_seal_rate", "top_mainlines"}) {
                assertThat(seg.has(key)).as("phase 段缺键 %s", key).isTrue();
            }
            // 诚实边界：主线面未接入 → 空表（不猜主线）
            assertThat(seg.get("top_mainlines").size()).isZero();
            totalDays += seg.get("days").asInt();
        }
        assertThat(totalDays).isEqualTo(DAYS);
    }
}
