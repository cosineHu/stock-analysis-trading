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
import static org.assertj.core.api.Assertions.within;

/**
 * M29-P2：判断对账端点 HTTP 契约（M13-P2 票的 FlowTest 欠账）——
 * {@code GET /api/retrospect?symbol=&since=&until=}。此前只有 app 层无（设计
 * 即直接 HTTP），唯一读面零覆盖：facts 手算值、锚点停牌顺延、空窗口/未知标的
 * 诚实形、regime 缺席如实 null、400/401 全部未锚定（与 M25 挖出 500 的 M18
 * 缺陷同构的盲区——序列化层无兜）。
 *
 * <p>种子：600100.SH 12 个工作日（→LAST=09-11）线性缓涨——close = 10+0.2(i−1)、
 * high=close×1.01、low=close×0.99、量 = 1e6+1e4·i。红线镜像：只算事实不评对错
 * （disclaimer 键），regime 面缺席 → regime_at_anchor/regime_latest null 不造。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RetrospectApiFlowTest {

    static final int DAYS = 12;
    static final LocalDate LAST = LocalDate.of(2026, 9, 11);
    static final String SYMBOL = "600100.SH";

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("retrospect-flow-data");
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

    static final List<LocalDate> DATES = businessDays();

    static List<LocalDate> businessDays() {
        List<LocalDate> out = new ArrayList<>(DAYS);
        LocalDate day = LAST;
        while (out.size() < DAYS) {
            if (day.getDayOfWeek().getValue() <= 5) {
                out.add(day);
            }
            day = day.minusDays(1);
        }
        java.util.Collections.reverse(out);
        return out;
    }

    static double closeAt(int i) {
        return 10.0 + 0.2 * (i - 1);
    }

    static double volumeAt(int i) {
        return 1_000_000.0 + 10_000.0 * i;
    }

    @BeforeAll
    void seedAndLogin() throws Exception {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= DAYS; i++) {
            double close = closeAt(i);
            KlineRow raw = new KlineRow(SYMBOL, DATES.get(i - 1), close * 0.995,
                    close * 1.01, close * 0.99, close, volumeAt(i), 5e8);
            rows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(0, 0))
                    .turnoverRate(5.0)
                    .build());
        }
        enrichedRepository.upsert(rows);
        alice = Api.loginClient(port, "m29retro");
    }

    private JsonNode get(String qs) throws Exception {
        return Api.call(port, alice, "GET", "/api/retrospect" + qs);
    }

    /**
     * 主路径：6 位裸代码归一 .SH；锚点 = since 当日收盘；facts 窗口 (since, LAST]
     * 手算（days/首末日期/change_pct/high/low/回撤=0/首末 3 根均量）；
     * regime 面缺席 → 两键如实 null；disclaimer 在位（红线：只并置事实）。
     */
    @Test
    @Order(1)
    void factsWindowHandComputedAndHonestRegime() throws Exception {
        // since = 第 7 根（索引 6）→ 窗口 = 第 8..12 根共 5 根
        LocalDate since = DATES.get(6);
        JsonNode resp = get("?symbol=600100&since=" + since);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("symbol").asText()).isEqualTo(SYMBOL);
        assertThat(body.get("until").asText()).isEqualTo(LAST.toString());

        assertThat(body.at("/anchor/date").asText()).isEqualTo(since.toString());
        assertThat(body.at("/anchor/close").asDouble()).isCloseTo(closeAt(7), within(1e-9));

        JsonNode facts = body.get("facts");
        assertThat(facts.get("days").asInt()).isEqualTo(5);
        assertThat(facts.get("first_date").asText()).isEqualTo(DATES.get(7).toString());
        assertThat(facts.get("last_date").asText()).isEqualTo(LAST.toString());
        assertThat(facts.get("last_close").asDouble()).isCloseTo(closeAt(12), within(1e-9));
        assertThat(facts.get("change_pct").asDouble())
                .isCloseTo((closeAt(12) / closeAt(7) - 1) * 100, within(1e-4));
        assertThat(facts.get("high").asDouble()).isCloseTo(closeAt(12) * 1.01, within(1e-6));
        assertThat(facts.get("low").asDouble()).isCloseTo(closeAt(8) * 0.99, within(1e-6));
        // 线性缓涨 → 峰谷回撤恒 0（事实值非缺数）
        assertThat(facts.get("max_drawdown_pct").asDouble()).isZero();
        assertThat(facts.get("volume_first3_avg").asDouble())
                .isCloseTo((volumeAt(8) + volumeAt(9) + volumeAt(10)) / 3, within(1e-6));
        assertThat(facts.get("volume_last3_avg").asDouble())
                .isCloseTo((volumeAt(10) + volumeAt(11) + volumeAt(12)) / 3, within(1e-6));

        // regime 未计算 → 两键如实 null（不造环境）
        assertThat(body.get("regime_at_anchor").isNull()).isTrue();
        assertThat(body.get("regime_latest").isNull()).isTrue();
        assertThat(body.get("disclaimer").asText()).isNotBlank();
    }

    /** 锚点停牌顺延：since 落在周末（无行日）→ 基准 = <= since 最近一根。 */
    @Test
    @Order(2)
    void anchorDefersToLatestBarAtOrBeforeSince() throws Exception {
        // 第 7 根 = 周五（09-04）、其后周六 09-05 无行 → 锚点仍 = 第 7 根
        LocalDate saturday = DATES.get(6).plusDays(1);
        assertThat(saturday.getDayOfWeek().name()).isEqualTo("SATURDAY");
        JsonNode resp = get("?symbol=" + SYMBOL + "&since=" + saturday);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/anchor/date").asText()).isEqualTo(DATES.get(6).toString());
        assertThat(resp.at("/body/facts/days").asInt()).isEqualTo(5);
    }

    /** 诚实边界：未知标的/空窗口 → days=0 + note；坏 since 400；匿名 401。 */
    @Test
    @Order(3)
    void honestEdgesAndValidation() throws Exception {
        JsonNode unknown = get("?symbol=999999.SZ&since=" + DATES.get(6));
        assertThat(unknown.get("status").asInt()).isEqualTo(200);
        assertThat(unknown.at("/body/facts/days").asInt()).isZero();
        assertThat(unknown.at("/body/facts/note").asText()).contains("锚定日附近无该标的");
        // anchor 键整体缺席（无基准不造空锚——at() 对缺席路径给 MissingNode，不能
        // 用 isNull 断言）
        assertThat(unknown.get("body").has("anchor")).isFalse();
        assertThat(unknown.at("/body/disclaimer").asText()).isNotBlank();

        // since = 最新分区 → 锚点有行但窗口空（事实未发生，无从并置）
        JsonNode sameDay = get("?symbol=" + SYMBOL + "&since=" + LAST);
        assertThat(sameDay.at("/body/anchor/close").asDouble()).isCloseTo(closeAt(12), within(1e-9));
        assertThat(sameDay.at("/body/facts/days").asInt()).isZero();
        assertThat(sameDay.at("/body/facts/note").asText()).contains("尚无交易日");

        assertThat(get("?symbol=" + SYMBOL + "&since=2026/09/04").get("status").asInt())
                .isEqualTo(400);
        assertThat(get("?symbol=" + SYMBOL).get("status").asInt()).isEqualTo(400);

        JsonNode anon = Api.call(port, Api.newClient(), "GET",
                "/api/retrospect?symbol=" + SYMBOL + "&since=" + DATES.get(6));
        assertThat(anon.get("status").asInt()).isEqualTo(401);
    }
}
