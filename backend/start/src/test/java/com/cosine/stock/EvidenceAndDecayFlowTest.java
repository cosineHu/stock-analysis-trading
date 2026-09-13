package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.track.TrackRepository;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.SignalInsert;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.net.CookieManager;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 吸收改进项 07+08 的 HTTP 面：回测证据链（run_card + VT 五道 hard gates，
 * 发起真实小回测后 evidence.passed=true + config_hash 在案）与策略衰减监测
 * （BUY 信号 +3 交易日前向对账：上行标的 healthy / 下行标的 critical）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EvidenceAndDecayFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("evidence-decay-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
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

    @Autowired
    TrackRepository trackRepository;

    static final LocalDate D1 = LocalDate.of(2026, 7, 1);
    static final int DAYS = 36;
    static final String RISING = "600001.SH";
    static final String FALLING = "000001.SZ";

    HttpClient alice;

    @BeforeAll
    void seed() throws Exception {
        // RISING：末 3 日 1/2/3 板（BacktestApiFlowTest 同形态，回测有平仓往返）；
        // FALLING：36 日单调跌（衰减对账：SELL 全 hit / BUY 全 miss）
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= DAYS; i++) {
            double risingClose = i == 34 ? 10.0 : i == 35 ? 11.0
                    : i == 36 ? 12.1 : i == 37 ? 0 : 10.0;
            risingClose = switch (i) {
                case 34 -> 10.0;
                case 35 -> 11.0;
                case 36 -> 12.1;
                default -> 10.0;
            };
            int streak = i >= 34 ? i - 33 : 0;
            rows.add(row(RISING, D1.plusDays(i - 1), risingClose * 0.995, risingClose, streak));
            double fallClose = 20.0 - (i - 1) * 0.1;
            rows.add(row(FALLING, D1.plusDays(i - 1), fallClose + 0.1, fallClose, 0));
        }
        enrichedRepository.upsert(rows);

        alice = Api.loginClient(port, "evidence");
        // 注册走真实 HTTP（用户隔离 id 由 API 分配），信号流水直种：
        // healthy 注册 = FALLING 上的 SELL（跌→hit）；critical 注册 = FALLING 上的 BUY
        long regHealthy = register();
        long regCritical = register();
        for (int d = 0; d < 10; d++) {
            LocalDate date = D1.plusDays(d);
            trackRepository.saveDailyRun(regHealthy, date, "{}", "{}",
                    List.of(new SignalInsert(FALLING, "SELL", "{}"),
                            new SignalInsert(FALLING, "SELL", "{}")));
            trackRepository.saveDailyRun(regCritical, date, "{}", "{}",
                    List.of(new SignalInsert(FALLING, "BUY", "{}"),
                            new SignalInsert(FALLING, "BUY", "{}")));
        }
    }

    /** 经 HTTP 创建注册（拿当前登录用户的真实注册 id）。 */
    long register() throws Exception {
        JsonNode created = Api.call(port, alice, "POST", "/api/track/registrations",
                "{\"strategy_ref\":\"ma_golden_cross\",\"symbols\":[\"" + FALLING + "\"],"
                        + "\"start_date\":\"" + D1 + "\"}");
        assertThat(created.get("status").asInt()).isEqualTo(200);
        return created.at("/body/data/id").asLong();
    }

    /** 经 HTTP 创建注册（拿当前登录用户的真实注册 id）。 */
    long register(String extraBody) throws Exception {
        JsonNode created = Api.call(port, alice, "POST", "/api/track/registrations",
                "{\"strategy_ref\":\"ma_golden_cross\",\"symbols\":[\"" + RISING + "\"],"
                        + "\"start_date\":\"" + D1 + "\"}");
        assertThat(created.get("status").asInt()).isEqualTo(200);
        return created.at("/body/data/id").asLong();
    }

    private static SignalInsert signal(String symbol) {
        return new SignalInsert(symbol, "BUY", "{}");
    }

    private static EnrichedRow row(String symbol, LocalDate date, double prev, double close,
                                   int streak) {
        KlineRow raw = new KlineRow(symbol, date, prev, close * 1.01, close * 0.99,
                close, 1_000_000.0, 5e8);
        return EnrichedRow.builder(raw, raw).streaks(new LimitStreak(streak, 0)).build();
    }

    @Test
    void decayStatesFromForwardAttribution() throws Exception {
        // 注册 1 = FALLING 上的 SELL（跌→命中）→ healthy；注册 2 = FALLING 上的 BUY → critical
        JsonNode rising = Api.call(port, alice, "GET", "/api/track/registrations/1/health");
        assertThat(rising.get("status").asInt()).isEqualTo(200);
        assertThat(rising.at("/body/data/state").asText()).isEqualTo("healthy");
        assertThat(rising.at("/body/data/recommended_action").asText()).isEqualTo("active");
        assertThat(rising.at("/body/data/evaluated").asInt()).isEqualTo(20);
        assertThat(rising.at("/body/data/hit_rate_3d").asDouble()).isEqualTo(1.0);

        JsonNode falling = Api.call(port, alice, "GET", "/api/track/registrations/2/health");
        assertThat(falling.at("/body/data/state").asText()).isEqualTo("critical");
        assertThat(falling.at("/body/data/recommended_action").asText()).isEqualTo("disabled");
        assertThat(falling.at("/body/data/hits").asInt()).isZero();

        JsonNode overview = Api.call(port, alice, "GET", "/api/track/health");
        assertThat(overview.at("/body/data").size()).isEqualTo(2);
        // 不存在的注册 → 400 TRACK-006（COLA BizException 形状；用户隔离由 find 谓词）
        JsonNode ghost = Api.call(port, alice, "GET", "/api/track/registrations/999/health");
        assertThat(ghost.get("status").asInt()).isEqualTo(400);
        assertThat(ghost.at("/body/errCode").asText()).isEqualTo("TRACK-006");
    }

    @Test
    void backtestEvidenceGatesPassOnHealthyRun() throws Exception {
        String body = "{\"strategy_id\":\"consecutive_limit_ups\",\"symbols\":[\"" + RISING + "\"],"
                + "\"matching\":\"open_t+1\","
                + "\"params\":{\"consecutive_limit_ups\":{\"min_boards\":1}},"
                + "\"start\":\"" + D1 + "\",\"end\":\"" + D1.plusDays(35) + "\"}";
        JsonNode launch = Api.call(port, alice, "POST", "/api/backtest/strategy/run", body);
        assertThat(launch.get("status").asInt()).isEqualTo(200);
        assertThat(launch.at("/body/ok").asBoolean()).isTrue();
        // 发起即取证据：运行中任务 fail-closed 在 exit 门（无终态负载）——证据面不代跑
        JsonNode running = Api.call(port, alice, "GET",
                "/api/backtest/strategy/evidence" + evidenceQs());
        if (!launch.at("/body/status").asText().equals("done")) {
            assertThat(running.at("/body/validation/passed").asBoolean()).isFalse();
        }

        // 证据面不代跑：轮询至任务终态（TTL 内同参命中既有任务）
        JsonNode evidence = null;
        for (int i = 0; i < 120; i++) {
            evidence = Api.call(port, alice, "GET", "/api/backtest/strategy/evidence" + evidenceQs());
            if (evidence.at("/body/done").asBoolean()) {
                break;
            }
            Thread.sleep(500);
        }
        assertThat(evidence).isNotNull();
        if (!evidence.at("/body/validation/passed").asBoolean()) {
            System.out.println("[evidence-debug] " + evidence);
        }
        assertThat(evidence.at("/body/done").asBoolean()).isTrue();
        // 健康任务：五道门全过（首败即停语义下 passed=true 要求门链无败）
        assertThat(evidence.at("/body/validation/passed").asBoolean()).isTrue();
        assertThat(evidence.at("/body/validation/gates").size()).isEqualTo(5);
        assertThat(evidence.at("/body/config_hash").asText()).hasSize(64);
        assertThat(evidence.at("/body/backtest/strategy_id").asText()).isEqualTo("consecutive_limit_ups");
    }

    static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** 证据端点 Query 串（与 stream/cancel 同链：fromQuery 解析后 canonical 定位）。 */
    static String evidenceQs() {
        return "?strategy_id=" + enc("consecutive_limit_ups")
                + "&symbols=" + enc(RISING)
                + "&matching=" + enc("open_t+1")
                + "&params=" + enc("{\"consecutive_limit_ups\":{\"min_boards\":1}}")
                + "&start=" + D1 + "&end=" + D1.plusDays(35);
    }
}
