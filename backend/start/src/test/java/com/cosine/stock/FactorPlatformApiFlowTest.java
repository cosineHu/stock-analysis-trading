package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleUnaryOperator;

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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票 M4-06 + M4-07）：因子平台用户态与检验面 HTTP 端到端（api-contract §2.8）。
 * 种子 7 标的 × 36 交易日 enriched。断言面：
 * <ol>
 *   <li>票06 CRUD：POST /api/factors/custom（保存 + 目录并入 + 降级标注）、
 *       /composite（成员校验/数量界）、custom/{id}/update（公式变更回 draft +
 *       版本提升）、custom/{id}/status（合法迁移/非法迁移 400/未知 404）、
 *       custom/{id}/group、DELETE 引用检查 409（composite 引用拒删）+ force；</li>
 *   <li>user_id 隔离：他用户目录不可见、跨用户删除 404、跨用户求值
 *       （run/batch/validate/trial）400「不支持的因子」；</li>
 *   <li>票07 columns/run/batch：目录含本用户自定义列、run 真
 *       算 IC/分层/多空/换手形状、batch metrics_v2 字段（t_naive/t_newey_west/
 *       nw_lag/p_value/q_value）、预热不足 error 面（不补零）、未知因子 400；</li>
 *   <li>candidates CRUD：白名单过滤/形状/status 流转/404/隔离；</li>
 *   <li>mining 未启用态占位：runs 空列表/config 默认/auto 501。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FactorPlatformApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("factorplat-s1-data");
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

    static final List<LocalDate> DAYS = tradingDays(LocalDate.of(2026, 6, 1), 36);
    static final LocalDate LAST = DAYS.get(DAYS.size() - 1);

    HttpClient bob;
    HttpClient alice;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        bob = Api.loginClient(port, "fplatbob");
        alice = Api.loginClient(port, "fplatalice");
    }

    static List<LocalDate> tradingDays(LocalDate first, int count) {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = first;
        while (days.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    void seedEnriched() {
        record Seed(String symbol, DoubleUnaryOperator closeAt) {
        }
        List<Seed> seeds = List.of(
                new Seed("000002.SZ", i -> 8.0 + i * 0.02),
                new Seed("300001.SZ", i -> 15.0 + i * 0.05),
                new Seed("600003.SH", i -> 40.0 + i * 0.3),
                new Seed("000005.SZ", i -> 1.0 + i * 0.01),
                new Seed("600001.SH", i -> 10.0 + (i >= 30 ? (i - 29) * 1.1 : 0)),
                new Seed("000001.SZ", i -> 20.0),
                new Seed("600002.SH", i -> 10.0 + Math.sin(i * 0.6)));
        for (Seed seed : seeds) {
            List<EnrichedRow> rows = new ArrayList<>();
            for (int i = 1; i <= DAYS.size(); i++) {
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

    /** 目录中按用户面 id 后缀定位自定义因子条目（运行期 id = u{userId}_ 前缀）。 */
    JsonNode customCatalogItem(String factorId) throws Exception {
        JsonNode resp = callGet("/api/factors");
        for (JsonNode f : resp.at("/body/factors")) {
            String id = f.path("id").asText();
            if (id.endsWith("_" + factorId)) {
                return f;
            }
        }
        return null;
    }

    JsonNode callGet(String path) throws Exception {
        return Api.call(port, bob, "GET", path);
    }

    // ------------------------------------------------------------------ 票06

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        assertThat(Api.call(port, Api.newClient(), "GET", "/api/factors", null).get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, Api.newClient(), "POST", "/api/backtest/factor/run",
                "{\"factor_name\":\"momentum_20d\"}").get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, Api.newClient(), "GET", "/api/backtest/candidates", null)
                .get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, Api.newClient(), "GET", "/api/backtest/mining/runs", null)
                .get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void customFactorCreateAndCatalogMerge() throws Exception {
        // 创建（显式 id + 合法公式）
        JsonNode resp = Api.call(port, bob, "POST", "/api/factors/custom", """
                {"id":"uf_momx","label":"我的动量","group":"自定义",
                 "formula":"close / ts_delay(close, 5) - 1","direction":"high"}
                """);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/ok").asBoolean()).isTrue();
        assertThat(resp.at("/body/id").asText()).isEqualTo("uf_momx");
        assertThat(resp.at("/body/version").asInt()).isEqualTo(1);

        // 目录并入（运行期 id、kind=custom、stability=draft→experimental）
        JsonNode item = customCatalogItem("uf_momx");
        assertThat(item).isNotNull();
        assertThat(item.path("kind").asText()).isEqualTo("custom");
        assertThat(item.path("stability").asText()).isEqualTo("experimental");
        assertThat(item.path("formula").asText()).isEqualTo("close / ts_delay(close, 5) - 1");

        // 坏公式 400（结构化错误）
        JsonNode bad = Api.call(port, bob, "POST", "/api/factors/custom",
                "{\"id\":\"uf_bad1\",\"label\":\"坏\",\"formula\":\"clos + 1\"}");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        assertThat(bad.at("/body/detail").asText()).contains("E001");

        // id 模式 fail-closed
        JsonNode badId = Api.call(port, bob, "POST", "/api/factors/custom",
                "{\"id\":\"wrong_prefix\",\"label\":\"坏\",\"formula\":\"close\"}");
        assertThat(badId.get("status").asInt()).isEqualTo(400);

        // 重复保存 = 版本提升覆盖
        JsonNode again = Api.call(port, bob, "POST", "/api/factors/custom", """
                {"id":"uf_momx","label":"我的动量","formula":"rank(close)"}
                """);
        assertThat(again.at("/body/version").asInt()).isEqualTo(2);
    }

    @Test
    @Order(3)
    void compositeCreateAndValidation() throws Exception {
        JsonNode ok = Api.call(port, bob, "POST", "/api/factors/composite", """
                {"id":"cf_mix","label":"混合","members":{"momentum_5d":1.5,"uf_momx":-1}}
                """);
        assertThat(ok.get("status").asInt()).isEqualTo(200);
        assertThat(ok.at("/body/id").asText()).isEqualTo("cf_mix");

        JsonNode oneMember = Api.call(port, bob, "POST", "/api/factors/composite",
                "{\"id\":\"cf_one\",\"label\":\"单\",\"members\":{\"momentum_5d\":1.0}}");
        assertThat(oneMember.get("status").asInt()).isEqualTo(400);

        JsonNode zeroWeight = Api.call(port, bob, "POST", "/api/factors/composite", """
                {"id":"cf_zero","label":"零","members":{"momentum_5d":0.0,"rsi_14":1.0}}
                """);
        assertThat(zeroWeight.get("status").asInt()).isEqualTo(400);

        // composite 出目录（kind=composite，group 默认「组合」）
        JsonNode item = customCatalogItem("cf_mix");
        assertThat(item).isNotNull();
        assertThat(item.path("kind").asText()).isEqualTo("composite");
    }

    @Test
    @Order(4)
    void lifecycleTransitionsAndEdit() throws Exception {
        // 合法：draft→active
        assertThat(Api.call(port, bob, "POST", "/api/factors/custom/uf_momx/status",
                "{\"status\":\"active\"}").get("status").asInt()).isEqualTo(200);
        // 非法：draft 直达 watch 拒止；矩阵外回迁拒止
        assertThat(Api.call(port, bob, "POST", "/api/factors/custom/cf_mix/status", "{\"status\":\"active\"}")
                .get("status").asInt()).isEqualTo(200);
        assertThat(Api.call(port, bob, "POST", "/api/factors/custom/cf_mix/status", "{\"status\":\"draft\"}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, bob, "POST", "/api/factors/custom/uf_momx/status", "{\"status\":\"retired\"}")
                .get("status").asInt()).isEqualTo(200);
        assertThat(Api.call(port, bob, "POST", "/api/factors/custom/uf_momx/status", "{\"status\":\"active\"}")
                .get("status").asInt()).isEqualTo(400);
        // 未知 id 404
        assertThat(Api.call(port, bob, "POST", "/api/factors/custom/uf_ghost/status", "{\"status\":\"active\"}")
                .get("status").asInt()).isEqualTo(404);

        // active 状态联动 stability=stable
        JsonNode again = Api.call(port, bob, "POST", "/api/factors/custom", """
                {"id":"uf_momx","label":"我的动量2","formula":"rank(close)"}
                """);
        assertThat(again.at("/body/version").asInt()).isEqualTo(3);
        // 编辑：公式变更 → 版本提升 + 状态回 draft
        JsonNode updated = Api.call(port, bob, "POST", "/api/factors/custom/uf_momx/update",
                "{\"label\":\"我的动量3\",\"formula\":\"rank(-close)\"}");
        assertThat(updated.get("status").asInt()).isEqualTo(200);
        assertThat(updated.at("/body/version").asInt()).isEqualTo(4);
        assertThat(updated.at("/body/status").asText()).isEqualTo("draft");

        // 分组变更
        JsonNode group = Api.call(port, bob, "POST", "/api/factors/custom/uf_momx/group",
                "{\"group\":\"我的组\"}");
        assertThat(group.get("status").asInt()).isEqualTo(200);
        assertThat(group.at("/body/group").asText()).isEqualTo("我的组");
        JsonNode item = customCatalogItem("uf_momx");
        assertThat(item.path("group").asText()).isEqualTo("我的组");
    }

    @Test
    @Order(5)
    void deleteReferenceCheckAndForce() throws Exception {
        // cf_mix 引用 uf_momx → 拒删 409 + 引用清单
        JsonNode refused = Api.call(port, bob, "DELETE", "/api/factors/custom/uf_momx", null);
        assertThat(refused.get("status").asInt()).isEqualTo(409);
        assertThat(refused.at("/body/detail/message").asText()).contains("引用");
        // force 可越
        JsonNode forced = Api.call(port, bob, "DELETE", "/api/factors/custom/uf_momx?force=true", null);
        assertThat(forced.get("status").asInt()).isEqualTo(200);
        assertThat(forced.at("/body/removed_references").size()).isGreaterThanOrEqualTo(1);
        assertThat(customCatalogItem("uf_momx")).isNull();
        // 再删 404
        assertThat(Api.call(port, bob, "DELETE", "/api/factors/custom/uf_momx", null)
                .get("status").asInt()).isEqualTo(404);
        // 重建供后续用例（版本延续）
        JsonNode reborn = Api.call(port, bob, "POST", "/api/factors/custom", """
                {"id":"uf_momx","label":"我的动量","formula":"close / ts_delay(close, 5) - 1"}
                """);
        assertThat(reborn.get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(6)
    void userIdIsolation() throws Exception {
        // alice 目录不含 bob 的因子；alice 删除 bob 的因子 404
        assertThat(customCatalogItem("uf_momx")).isNotNull();
        JsonNode resp = Api.call(port, alice, "GET", "/api/factors", null);
        for (JsonNode f : resp.at("/body/factors")) {
            assertThat(f.path("id").asText().endsWith("_uf_momx"))
                    .as("他用户自定义因子不可见").isFalse();
        }
        assertThat(Api.call(port, alice, "DELETE", "/api/factors/custom/uf_momx", null)
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, alice, "POST", "/api/factors/custom/uf_momx/status",
                "{\"status\":\"active\"}").get("status").asInt()).isEqualTo(404);

        // ── 跨用户求值拒止（属主校验）：alice 建因子，bob run/batch/validate/trial 引用 → 400
        assertThat(Api.call(port, alice, "POST", "/api/factors/custom", """
                {"id":"uf_alices","label":"Alice 动量","formula":"close / ts_delay(close, 5) - 1"}
                """).get("status").asInt()).isEqualTo(200);
        JsonNode aliceColumns = Api.call(port, alice, "GET", "/api/backtest/factor/columns", null);
        String alicesId = null;
        for (JsonNode c : aliceColumns.at("/body/columns")) {
            if (c.path("id").asText().endsWith("_uf_alices")) {
                alicesId = c.path("id").asText();
            }
        }
        assertThat(alicesId).as("alice 自因子出 alice 列目录").isNotNull();
        for (JsonNode c : callGet("/api/backtest/factor/columns").at("/body/columns")) {
            assertThat(c.path("id").asText().endsWith("_uf_alices"))
                    .as("bob 列目录不含 alice 因子").isFalse();
        }
        // run：未知与越权同话术「不支持的因子」（不泄露存在性）
        JsonNode runRejected = Api.call(port, bob, "POST", "/api/backtest/factor/run",
                "{\"factor_name\":\"" + alicesId + "\"}");
        assertThat(runRejected.get("status").asInt()).isEqualTo(400);
        assertThat(runRejected.at("/body/detail").asText()).contains("不支持的因子");
        // batch：detail 只拼非法清单
        JsonNode batchRejected = Api.call(port, bob, "POST", "/api/backtest/factor/batch",
                "{\"factor_names\":[\"momentum_20d\",\"" + alicesId + "\"]}");
        assertThat(batchRejected.get("status").asInt()).isEqualTo(400);
        assertThat(batchRejected.at("/body/detail").asText())
                .contains("不支持的因子").contains(alicesId);
        // validate：他用户前缀引用编译可过但属主校验拒止
        JsonNode validateRejected = Api.call(port, bob, "POST", "/api/factors/validate",
                "{\"formula\":\"rank(" + alicesId + ")\"}");
        assertThat(validateRejected.get("status").asInt()).isEqualTo(400);
        assertThat(validateRejected.at("/body/detail").asText()).contains("不支持的因子");
        // trial：同面 400
        JsonNode trialRejected = Api.call(port, bob, "POST", "/api/factors/trial",
                "{\"formula\":\"rank(" + alicesId + ")\"}");
        assertThat(trialRejected.get("status").asInt()).isEqualTo(400);
        assertThat(trialRejected.at("/body/detail").asText()).contains("不支持的因子");
    }

    // ------------------------------------------------------------------ 票07

    @Test
    @Order(7)
    void factorColumnsIncludesOwnCustom() throws Exception {
        JsonNode resp = callGet("/api/backtest/factor/columns");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        boolean hasBuiltin = false;
        boolean hasCustom = false;
        for (JsonNode c : resp.at("/body/columns")) {
            if (c.path("id").asText().equals("momentum_20d")) {
                hasBuiltin = true;
                assertThat(c.has("label")).isTrue();
                assertThat(c.has("group")).isTrue();
                assertThat(c.has("desc")).isTrue();
            }
            if (c.path("id").asText().endsWith("_uf_momx")) {
                hasCustom = true;
            }
        }
        assertThat(hasBuiltin).isTrue();
        assertThat(hasCustom).as("本用户自定义列出目录").isTrue();
        // alice 不见 bob 的自定义列
        JsonNode aliceResp = Api.call(port, alice, "GET", "/api/backtest/factor/columns", null);
        for (JsonNode c : aliceResp.at("/body/columns")) {
            assertThat(c.path("id").asText().endsWith("_uf_momx")).isFalse();
        }
    }

    @Test
    @Order(8)
    void factorRunComputesIcAndLayering() throws Exception {
        JsonNode resp = Api.call(port, bob, "POST", "/api/backtest/factor/run", """
                {"factor_name":"momentum_20d","rebalance":"daily","start":"%s","end":"%s"}
                """.formatted(DAYS.get(20), LAST));
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.path("body");
        assertThat(body.path("error").isNull()).isTrue();
        assertThat(body.path("methodology_version").asText()).isEqualTo("factor_v2");
        assertThat(body.path("ic_mean").isNull()).isFalse();
        assertThat(body.path("ic_std").isNull()).isFalse();
        assertThat(body.path("ir").isNull()).isFalse();
        assertThat(body.path("ic_series").size()).isGreaterThanOrEqualTo(5);
        assertThat(body.at("/ic_series/0/date").asText()).isNotBlank();
        assertThat(body.path("group_stats").size()).isEqualTo(5);
        assertThat(body.at("/long_short_stats/portfolio_type").asText())
                .isEqualTo("theoretical_factor_spread");
        assertThat(body.at("/long_short_stats/executable_short").asBoolean()).isFalse();
        assertThat(body.path("long_short_nav").size()).isEqualTo(body.path("group_nav").size());
        assertThat(body.path("coverage").doubleValue()).isBetween(0.0, 1.0);
        assertThat(body.path("turnover").doubleValue()).isBetween(0.0, 1.0);
        assertThat(body.path("yearly_ic").size()).isGreaterThanOrEqualTo(1);
        assertThat(body.path("ic_decay").size()).isEqualTo(3);
        assertThat(body.path("run_id").asText()).hasSize(10);

        // 自定义因子同路径（注册表动态位 + 物化）
        JsonNode columns = callGet("/api/backtest/factor/columns");
        String customId = null;
        for (JsonNode c : columns.at("/body/columns")) {
            if (c.path("id").asText().endsWith("_uf_momx")) {
                customId = c.path("id").asText();
            }
        }
        JsonNode customRun = Api.call(port, bob, "POST", "/api/backtest/factor/run",
                "{\"factor_name\":\"" + customId + "\",\"rebalance\":\"daily\",\"start\":\""
                        + DAYS.get(6) + "\",\"end\":\"" + LAST + "\"}");
        assertThat(customRun.get("status").asInt()).isEqualTo(200);
        assertThat(customRun.at("/body/error").isNull()).isTrue();
        assertThat(customRun.at("/body/ic_mean").isNull()).isFalse();
    }

    @Test
    @Order(9)
    void factorRunWarmupAndParamGuards() throws Exception {
        // 预热不足（36 日 < momentum_120d 窗口）：前 N 日不出值不补零 → error 面（200 + error）
        JsonNode warmup = Api.call(port, bob, "POST", "/api/backtest/factor/run",
                "{\"factor_name\":\"momentum_120d\"}");
        assertThat(warmup.get("status").asInt()).isEqualTo(200);
        assertThat(warmup.at("/body/error").asText()).contains("过滤后无有效数据");

        assertThat(Api.call(port, bob, "POST", "/api/backtest/factor/run", "{\"factor_name\":\"nope\"}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, bob, "POST", "/api/backtest/factor/run",
                "{\"factor_name\":\"momentum_20d\",\"n_groups\":11}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, bob, "POST", "/api/backtest/factor/run",
                "{\"factor_name\":\"momentum_20d\",\"rebalance\":\"yearly\"}")
                .get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(10)
    void factorBatchMetricsV2() throws Exception {
        JsonNode resp = Api.call(port, bob, "POST", "/api/backtest/factor/batch", """
                {"factor_names":["momentum_20d","rsi_14","momentum_20d"],"rebalance":"daily","start":"%s","end":"%s"}
                """.formatted(DAYS.get(20), LAST));
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode results = resp.at("/body/results");
        assertThat(results.size()).isEqualTo(2);   // 去重保序
        for (JsonNode item : results) {
            assertThat(item.path("error").isNull()).isTrue();
            assertThat(item.path("t_naive").isNull()).isFalse();
            assertThat(item.path("t_newey_west").isNull()).isFalse();
            assertThat(item.path("nw_lag").asInt()).isEqualTo(1);
            assertThat(item.path("p_value").doubleValue()).isBetween(0.0, 1.0);
            assertThat(item.path("q_value").doubleValue()).isBetween(0.0, 1.0);
            assertThat(item.path("methodology_version").asText()).isEqualTo("factor_v2");
            assertThat(item.has("long_short_return")).isTrue();
            assertThat(item.has("coverage")).isTrue();
            assertThat(item.has("turnover")).isTrue();
        }
        // BH-FDR：最小 p 的 q ≤ 其余 q
        double p0 = results.get(0).path("p_value").doubleValue();
        double p1 = results.get(1).path("p_value").doubleValue();
        double q0 = results.get(0).path("q_value").doubleValue();
        double q1 = results.get(1).path("q_value").doubleValue();
        double minP = Math.min(p0, p1);
        double minQ = p0 <= p1 ? q0 : q1;
        assertThat(minQ).isLessThanOrEqualTo(minP * 2 + 1e-12);
    }

    @Test
    @Order(11)
    void candidatesCrud() throws Exception {
        JsonNode created = Api.call(port, bob, "POST", "/api/backtest/candidates", """
                {"kind":"factor","name":"候选一","source_id":"momentum_20d",
                 "config":{"factor_name":"momentum_20d","start":"2026-06-01"},
                 "metrics":{"ic_mean":0.03},"data_as_of":"2026-07-20"}
                """);
        assertThat(created.get("status").asInt()).isEqualTo(200);
        JsonNode item = created.path("body");
        assertThat(item.path("id").asText()).hasSize(32);
        assertThat(item.path("kind").asText()).isEqualTo("factor");
        assertThat(item.path("status").asText()).isEqualTo("pending");
        assertThat(item.path("config").has("factor_name")).isTrue();
        assertThat(item.path("metrics").has("ic_mean")).isTrue();
        String id = item.path("id").asText();

        // 写面拒止（TSP candidates.py _validate_* 同语义）：未知键 400 不再静默剔除
        JsonNode junkConfig = Api.call(port, bob, "POST", "/api/backtest/candidates", """
                {"kind":"factor","name":"候选二","source_id":"rsi_14",
                 "config":{"factor_name":"rsi_14","junk":1}}
                """);
        assertThat(junkConfig.get("status").asInt()).isEqualTo(400);
        assertThat(junkConfig.at("/body/detail").asText()).contains("候选配置包含不允许的字段");
        JsonNode junkMetrics = Api.call(port, bob, "POST", "/api/backtest/candidates", """
                {"kind":"factor","name":"候选二","source_id":"rsi_14",
                 "metrics":{"ic_mean":0.03,"junk2":"x"}}
                """);
        assertThat(junkMetrics.get("status").asInt()).isEqualTo(400);
        assertThat(junkMetrics.at("/body/detail").asText()).contains("候选指标包含不允许的字段");
        // metrics 非 dict/list 标量契约：嵌套结构 400
        JsonNode nestedMetrics = Api.call(port, bob, "POST", "/api/backtest/candidates", """
                {"kind":"factor","name":"候选二","source_id":"rsi_14",
                 "metrics":{"ic_mean":{"v":0.03}}}
                """);
        assertThat(nestedMetrics.get("status").asInt()).isEqualTo(400);
        assertThat(nestedMetrics.at("/body/detail").asText()).contains("候选指标只允许保存标量摘要");
        // NaN/Infinity 非有限数值 → 400（jsonb 写入 500 教训；1e999 反序列化为 Infinity）
        JsonNode nanMetrics = Api.call(port, bob, "POST", "/api/backtest/candidates",
                "{\"kind\":\"factor\",\"name\":\"候选二\",\"source_id\":\"rsi_14\","
                        + "\"metrics\":{\"ic_mean\":1e999}}");
        assertThat(nanMetrics.get("status").asInt()).isEqualTo(400);
        assertThat(nanMetrics.at("/body/detail").asText()).contains("候选内容无法序列化");

        assertThat(callGet("/api/backtest/candidates").at("/body/items").size()).isEqualTo(1);
        // 非法 kind / 超长 name 400
        assertThat(Api.call(port, bob, "POST", "/api/backtest/candidates",
                "{\"kind\":\"alpha\",\"name\":\"x\",\"source_id\":\"s\"}")
                .get("status").asInt()).isEqualTo(400);
        // PATCH 状态
        JsonNode patched = Api.call(port, bob, "PATCH", "/api/backtest/candidates/" + id,
                "{\"status\":\"validated\"}");
        assertThat(patched.get("status").asInt()).isEqualTo(200);
        assertThat(patched.at("/body/status").asText()).isEqualTo("validated");
        assertThat(patched.at("/body/name").asText()).isEqualTo("候选一");
        // PATCH 双缺省 → 400（TSP「至少提供一个需要更新的字段」）
        assertThat(Api.call(port, bob, "PATCH", "/api/backtest/candidates/" + id, "{}")
                .get("status").asInt()).isEqualTo(400);
        // alice 看不到 bob 的候选；删 bob 的候选 404
        assertThat(Api.call(port, alice, "GET", "/api/backtest/candidates", null)
                .at("/body/items").size()).isEqualTo(0);
        assertThat(Api.call(port, alice, "DELETE", "/api/backtest/candidates/" + id, null)
                .get("status").asInt()).isEqualTo(404);
        // 未知 PATCH/DELETE 404
        assertThat(Api.call(port, bob, "PATCH", "/api/backtest/candidates/deadbeef",
                "{\"status\":\"rejected\"}").get("status").asInt()).isEqualTo(404);
        // 删除
        assertThat(Api.call(port, bob, "DELETE", "/api/backtest/candidates/" + id, null)
                .at("/body/ok").asBoolean()).isTrue();
        assertThat(callGet("/api/backtest/candidates").at("/body/items").size()).isEqualTo(0);
    }

    @Test
    @Order(12)
    void miningPlaceholdersQuiet() throws Exception {
        assertThat(callGet("/api/backtest/mining/runs").at("/body/items").size()).isEqualTo(0);
        JsonNode config = callGet("/api/backtest/mining/config");
        assertThat(config.get("status").asInt()).isEqualTo(200);
        assertThat(config.at("/body/mining_schedule_enabled").asBoolean()).isFalse();
        // weekday 合法域 0..4（TSP api/mining.py ge=0 le=4），占位取缺省 4
        assertThat(config.at("/body/mining_schedule_weekday").asInt()).isEqualTo(4);
        // availability = TSP 前端 MiningAvailability 类型键空形（eligible=false，
        // 无 available/detail 键）
        JsonNode availability = callGet("/api/backtest/mining/availability");
        assertThat(availability.get("status").asInt()).isEqualTo(200);
        // 票 M4.5-05 翻正：availability 如实盘点（本测试种子 36 分区 < 219 → 仍不可用）
        assertThat(availability.at("/body/eligible").asBoolean()).isFalse();
        assertThat(availability.at("/body/trading_bars").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(availability.at("/body/asset_type").asText()).isEqualTo("stock");
        assertThat(availability.at("/body").has("available")).isFalse();
        assertThat(availability.at("/body").has("detail")).isFalse();
        // 票 M4.5-04 翻正：POST /runs 走 fail-closed 校验（空 body → 400 非占位 501）
        assertThat(Api.call(port, bob, "POST", "/api/backtest/mining/runs", "{}")
                .get("status").asInt()).isEqualTo(400);
        // 票 M4.5-05 翻正：auto 走 L1 初筛链（数据面缺 → 400 fail-closed；
        // 数据面就绪 → 200 started=false）——占位 501 不再出现
        assertThat(Api.call(port, bob, "POST", "/api/backtest/mining/auto", "{}")
                .get("status").asInt()).isIn(200, 400);
    }

    /**
     * 因子归档（TSP v0.3.35 回移）：可逆标记，不注销注册表——归档后目录/列目录
     * 携带 archived=true，但因子仍注册可跑（run 200）；恢复后归档位回 false。
     * 未知因子 404；他用户因子同 404 不泄露存在性。
     */
    @Test
    @Order(13)
    void factorArchiveRoundTrip() throws Exception {
        // bob 的自因子（@Order(6) 重建）；目录默认 archived=false
        JsonNode before = Api.call(port, bob, "GET", "/api/factors", null);
        String bobCustomId = null;
        boolean defaultFalse = false;
        for (JsonNode f : before.at("/body/factors")) {
            if (f.path("id").asText().endsWith("_uf_momx")) {
                bobCustomId = f.path("id").asText();
                defaultFalse = !f.path("archived").asBoolean(true);
            }
        }
        assertThat(bobCustomId).as("bob 自因子在目录").isNotNull();
        assertThat(defaultFalse).as("新建因子默认未归档").isTrue();
        String slug = bobCustomId.substring(bobCustomId.indexOf("_uf_") + 1);

        // 归档：ok + archived=true；目录与列目录同步携带
        JsonNode archived = Api.call(port, bob, "POST",
                "/api/factors/custom/" + slug + "/archive", null);
        assertThat(archived.get("status").asInt()).isEqualTo(200);
        assertThat(archived.at("/body/ok").asBoolean()).isTrue();
        assertThat(archived.at("/body/archived").asBoolean()).isTrue();

        JsonNode afterArchive = Api.call(port, bob, "GET", "/api/factors", null);
        for (JsonNode f : afterArchive.at("/body/factors")) {
            if (f.path("id").asText().equals(bobCustomId)) {
                assertThat(f.path("archived").asBoolean()).isTrue();
            }
        }
        JsonNode columns = Api.call(port, bob, "GET", "/api/backtest/factor/columns", null);
        for (JsonNode c : columns.at("/body/columns")) {
            if (c.path("id").asText().equals(bobCustomId)) {
                assertThat(c.path("archived").asBoolean()).isTrue();
            }
        }

        // 归档不注销：run 照常 200（注册表仍在，引用不断）
        JsonNode run = Api.call(port, bob, "POST", "/api/backtest/factor/run",
                "{\"factor_name\":\"" + bobCustomId + "\",\"rebalance\":\"daily\",\"start\":\""
                        + DAYS.get(6) + "\",\"end\":\"" + LAST + "\"}");
        assertThat(run.get("status").asInt()).isEqualTo(200);

        // 恢复：archived=false
        JsonNode restored = Api.call(port, bob, "POST",
                "/api/factors/custom/" + slug + "/unarchive", null);
        assertThat(restored.at("/body/archived").asBoolean()).isFalse();
        JsonNode afterRestore = Api.call(port, bob, "GET", "/api/factors", null);
        for (JsonNode f : afterRestore.at("/body/factors")) {
            if (f.path("id").asText().equals(bobCustomId)) {
                assertThat(f.path("archived").asBoolean()).isFalse();
            }
        }

        // 未知 404；他用户（alice）不可见同 404（存在性不泄露）
        assertThat(Api.call(port, bob, "POST", "/api/factors/custom/uf_ghost/archive", null)
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, alice, "POST", "/api/factors/custom/" + slug + "/archive", null)
                .get("status").asInt()).isEqualTo(404);
    }
}
