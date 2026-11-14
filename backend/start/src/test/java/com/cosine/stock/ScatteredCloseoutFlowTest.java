package com.cosine.stock;

import com.cosine.stock.testsupport.Api;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 零散缺口收尾（docs/scattered-endpoint-closeout-2026-11-12.md）新端点契约：
 * <ol>
 *   <li><b>levels 空数据是 200 诚实空形</b>——前端按 summary 渲染副标题，
 *       返 4xx/5xx 会整页崩；days 越界走 BizException 缺省 400；</li>
 *   <li><b>能力缺口族状态语义</b>——「能力不存在」400（RPS/SECTOR/mainline；
 *       REGIME 四面已真做迁出，另验空历史诚实 200 形状），
 *       「按名定位空集」404（SOURCE-PKG-404 必须显式登记，未登记退化 400）；</li>
 *   <li><b>盘中订阅租约成功空形</b>——lease_seconds=0 是成功响应不是错误
 *       （前端 catch 静默容错，弹错比空租约更不诚实）。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(600)
@Testcontainers
class ScatteredCloseoutFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("scattered-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("AI_API_KEY", () -> "");
        registry.add("AI_BASE_URL", () -> "");
        registry.add("AI_MODEL_NAME", () -> "test-model");
        registry.add("agentscope.openai.model-name", () -> "test-model");
        registry.add("agentscope.openai.api-key", () -> "test-key");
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

    HttpClient client;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "asclose");
    }

    // ── GET /api/stock-analysis/levels ──

    @Test
    void levelsRejectsDaysOutOfBounds() throws Exception {
        var low = Api.call(port, client, "GET", "/api/stock-analysis/levels?symbol=000001.SZ&days=29");
        assertThat(low.get("status").asInt()).isEqualTo(400);
        assertThat(low.at("/body/errCode").asText()).isEqualTo("LEVELS-002");
        var high = Api.call(port, client, "GET", "/api/stock-analysis/levels?symbol=000001.SZ&days=501");
        assertThat(high.get("status").asInt()).isEqualTo(400);
        assertThat(high.at("/body/errCode").asText()).isEqualTo("LEVELS-002");
    }

    @Test
    void levelsRequiresSymbol() throws Exception {
        // 空串 symbol → BizException LEVELS-001；缺参 → 框架 MissingRequestParam 400（非 Biz 形状）
        var blank = Api.call(port, client, "GET", "/api/stock-analysis/levels?symbol=&days=120");
        assertThat(blank.get("status").asInt()).isEqualTo(400);
        assertThat(blank.at("/body/errCode").asText()).isEqualTo("LEVELS-001");
        var miss = Api.call(port, client, "GET", "/api/stock-analysis/levels");
        assertThat(miss.get("status").asInt()).isEqualTo(400);
    }

    /** 无本地数据 → HTTP 200 + 全空 levels + close null + summary=无数据（上游空分支同款）。 */
    @Test
    void levelsEmptyDataIsHonest200Shape() throws Exception {
        var res = Api.call(port, client, "GET",
                "/api/stock-analysis/levels?symbol=999999.SZ&days=120");
        assertThat(res.get("status").asInt()).isEqualTo(200);
        assertThat(res.at("/body/summary").asText()).isEqualTo("无数据");
        assertThat(res.at("/body/close").isNull()).isTrue();
        assertThat(res.at("/body/dates").isArray()).isTrue();
        assertThat(res.at("/body/dates").size()).isZero();
        assertThat(res.at("/body/series").size()).isZero();
        // 11 组键全部在位且为空数组（前端按 key 渲染开关按钮）
        for (String key : new String[]{"sr", "pivot", "extreme", "boll", "keltner_s",
                "keltner_m", "keltner_l", "atr_stop", "gap", "fib", "round"}) {
            assertThat(res.at("/body/levels/" + key).isArray())
                    .as("levels.%s 必须在位", key).isTrue();
            assertThat(res.at("/body/levels/" + key).size()).isZero();
        }
    }

    // ── 能力缺口族：具名拒绝（400）/ 空集定位（404） ──

    @Test
    void capabilityGapsAreNamedRejects() throws Exception {
        record Expect(String method, String path, String errCode) {
        }
        for (Expect e : new Expect[]{
                // regime 四面已真做（RegimeTspController，REGIME 族真做轮迁出）；
                // mainline 的 rank 面仍拒；rps rotation/rotation-analyze 与
                // sector-rotation 已于 RPS-501/SECTOR-501 轮迁出真做（诚实空形 200）
                new Expect("GET", "/api/regime/mainline", "REGIME-ML-001"),
                new Expect("GET", "/api/ext-pages/any/bundle.js", "EXT-PAGE-501"),
                new Expect("POST", "/api/extension-packages", "EXT-PKG-501")}) {
            var res = Api.call(port, client, e.method(), e.path(), "{}");
            assertThat(res.get("status").asInt())
                    .as("%s %s 应 400（能力不存在，非资源不存在）", e.method(), e.path())
                    .isEqualTo(400);
            assertThat(res.at("/body/errCode").asText())
                    .as("%s %s 错误码", e.method(), e.path())
                    .isEqualTo(e.errCode());
        }
    }

    /** regime 查询面真做后的空历史诚实形状（200 + 空 rows/{row:null}）。 */
    @Test
    void regimeQueriesServeHonestEmptyShapes() throws Exception {
        var latest = Api.call(port, client, "GET", "/api/regime/latest");
        assertThat(latest.get("status").asInt()).isEqualTo(200);
        assertThat(latest.at("/body/row").isNull()).isTrue();
        var history = Api.call(port, client, "GET", "/api/regime/history?limit=10");
        assertThat(history.get("status").asInt()).isEqualTo(200);
        assertThat(history.at("/body/rows").isArray()).isTrue();
        assertThat(history.at("/body/total").asInt()).isZero();
        var states = Api.call(port, client, "GET", "/api/regime/states?days=10");
        assertThat(states.get("status").asInt()).isEqualTo(200);
        assertThat(states.at("/body/days").asInt()).isZero();
        var phases = Api.call(port, client, "GET", "/api/regime/phases");
        assertThat(phases.get("status").asInt()).isEqualTo(200);
        assertThat(phases.at("/body/segments").isArray()).isTrue();
        assertThat(phases.at("/body/total").asInt()).isZero();
        // 空数据 recompute：computed=0（不造数）
        var recompute = Api.call(port, client, "POST", "/api/regime/recompute", "{}");
        assertThat(recompute.get("status").asInt()).isEqualTo(200);
        assertThat(recompute.at("/body/computed").asInt()).isZero();
        // 越界参数 400
        assertThat(Api.call(port, client, "GET",
                "/api/regime/history?limit=0").get("status").asInt()).isEqualTo(400);
    }

    /** RPS/板块轮动面真做后的诚实空形状（200：无维度映射/分钟数据不造数）。 */
    @Test
    void rpsSectorRotationServeHonestEmptyShapes() throws Exception {
        var rotation = Api.call(port, client, "GET", "/api/rps/rotation");
        assertThat(rotation.get("status").asInt()).isEqualTo(200);
        assertThat(rotation.at("/body/dates").isArray()).isTrue();
        assertThat(rotation.at("/body/dates").size()).isZero();
        assertThat(rotation.at("/body/concept_count").asInt()).isZero();
        var sector = Api.call(port, client, "GET", "/api/sector-rotation");
        assertThat(sector.get("status").asInt()).isEqualTo(200);
        assertThat(sector.at("/body/status").asText()).isEqualTo("no_data");
        // 越界/非法参数 400（上游 Query 校验与 ValueError 同语义）
        assertThat(Api.call(port, client, "GET",
                "/api/rps/rotation?days=5").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "GET",
                "/api/rps/rotation?kind=bogus").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "GET",
                "/api/sector-rotation?bucket=3").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "GET",
                "/api/sector-rotation?sort_by=bogus").get("status").asInt()).isEqualTo(400);
    }

    /** 空集定位：SOURCE-PKG-404 显式登记 404（未登记码缺省 400 会偏离语义）。 */
    @Test
    void sourcePackageManageIs404() throws Exception {
        var res = Api.call(port, client, "POST",
                "/api/custom/source-packages/nope/manage", "{}");
        assertThat(res.get("status").asInt()).isEqualTo(404);
        assertThat(res.at("/body/errCode").asText()).isEqualTo("SOURCE-PKG-404");
    }

    /** 盘中订阅租约：成功空形（lease_seconds=0），非错误。 */
    @Test
    void intradaySubscriptionLeaseIsHonestNoop() throws Exception {
        var put = Api.call(port, client, "PUT",
                "/api/intraday/subscriptions/browser-1", "{}");
        assertThat(put.get("status").asInt()).isEqualTo(200);
        assertThat(put.at("/body/lease_seconds").asInt()).isZero();
        var del = Api.call(port, client, "DELETE", "/api/intraday/subscriptions/browser-1");
        assertThat(del.get("status").asInt()).isEqualTo(200);
        assertThat(del.at("/body/status").asText()).isEqualTo("released");
    }

    // ── mining lock：受管 worker 诚实最小形状 ──

    @Test
    void miningLockShapeIsSingleProcessManagedWorker() throws Exception {
        var get = Api.call(port, client, "GET", "/api/backtest/mining/lock");
        assertThat(get.get("status").asInt()).isEqualTo(200);
        assertThat(get.at("/body/mine").asBoolean()).isTrue();
        assertThat(get.at("/body/force_releasable").asBoolean()).isFalse();
        assertThat(get.at("/body/stale_after_seconds").asInt()).isEqualTo(600);
        assertThat(get.at("/body/active_runs").asInt()).isZero();
        // recover 幂等同形
        var recover = Api.call(port, client, "POST", "/api/backtest/mining/lock/recover", "{}");
        assertThat(recover.get("status").asInt()).isEqualTo(200);
        assertThat(recover.at("/body/mine").asBoolean()).isTrue();
        // force-release 拒绝并给出替代路径（单进程无跨进程锁可强拆）
        var force = Api.call(port, client, "POST", "/api/backtest/mining/lock/force-release", "{}");
        assertThat(force.get("status").asInt()).isEqualTo(400);
        assertThat(force.at("/body/errCode").asText()).isEqualTo("MINING-LOCK-501");
    }

    // ── watchlist/prepare：形状门 + 自选白名单 ──

    @Test
    void prepareValidatesSymbolCount() throws Exception {
        var empty = Api.call(port, client, "POST", "/api/watchlist/prepare",
                "{\"symbols\":[]}");
        assertThat(empty.get("status").asInt()).isEqualTo(400);
        assertThat(empty.at("/body/errCode").asText()).isEqualTo("WATCHLIST-PREP-002");
        var noBody = Api.call(port, client, "POST", "/api/watchlist/prepare", "null");
        assertThat(noBody.get("status").asInt()).isEqualTo(400);
        assertThat(noBody.at("/body/errCode").asText()).isEqualTo("WATCHLIST-PREP-002");
    }

    /** 未加入自选的标的整请求 400——防止 prepare 被当万能取数口。 */
    @Test
    void prepareRejectsSymbolsOutsideWatchlist() throws Exception {
        var res = Api.call(port, client, "POST", "/api/watchlist/prepare",
                "{\"symbols\":[\"999999.SZ\"]}");
        assertThat(res.get("status").asInt()).isEqualTo(400);
        assertThat(res.at("/body/errCode").asText()).isEqualTo("WATCHLIST-PREP-001");
        assertThat(res.at("/body/errMessage").asText()).contains("自选");
    }

    // ── data integrity：报告面 + repair 具名拒绝 ──

    @Test
    void integrityReportIsEmptyHonestShape() throws Exception {
        var get = Api.call(port, client, "GET", "/api/data/integrity");
        assertThat(get.get("status").asInt()).isEqualTo(200);
        assertThat(get.get("body").has("report")).isTrue();
        // report 键恒在位；值要么 null（无报告不造数），要么是合法报告（version=1）——
        // 同类内其他用例可能已触发扫描落盘，两种都是诚实形状
        if (!get.at("/body/report").isNull()) {
            assertThat(get.at("/body/report/version").asInt()).isEqualTo(1);
        }
    }

    /** repair 已真做（2026-11-13）：report_id 形状校验 400 + 报告不一致 409。 */
    @Test
    void integrityRepairValidatesReportId() throws Exception {
        var badShape = Api.call(port, client, "POST", "/api/data/integrity/repair", "{}");
        assertThat(badShape.get("status").asInt()).isEqualTo(400);
        assertThat(badShape.at("/body/errCode").asText()).isEqualTo("INTEGRITY-002");

        var stale = Api.call(port, client, "POST", "/api/data/integrity/repair",
                "{\"report_id\":\"" + "0".repeat(32) + "\"}");
        assertThat(stale.get("status").asInt()).isEqualTo(409);
        assertThat(stale.at("/body/errCode").asText()).isEqualTo("INTEGRITY-409");
    }

    /** 自检端到端：异步 job 完成 → 报告落盘（空目录 → 全族 no_data 的诚实报告）。 */
    @Test
    void integrityScanJobCompletesAndWritesReport() throws Exception {
        var scan = Api.call(port, client, "POST", "/api/data/integrity/scan",
                "{\"lookback_days\":30,\"asset_types\":[\"stock\"]}");
        assertThat(scan.get("status").asInt()).isEqualTo(200);
        assertThat(scan.at("/body/job_id").asText()).isNotBlank();
        // 轮询至报告落盘（空目录扫描瞬时完成；上限 ~25s）
        for (int i = 0; i < 125; i++) {
            var get = Api.call(port, client, "GET", "/api/data/integrity");
            if (!get.at("/body/report").isNull()) {
                assertThat(get.at("/body/report/version").asInt()).isEqualTo(1);
                return;
            }
            Thread.sleep(200);
        }
        Assertions.fail("25s 内未见完整性报告落盘");
    }

    // ── watchlist/prepare 端到端：先入自选再补齐 ──

    /** 无密钥环境：取数通道失败 → 全批 failed/no_data（诚实状态，绝不该 ready）。 */
    @Test
    void prepareForSavedSymbolReportsHonestPerSymbolStatus() throws Exception {
        var add = Api.call(port, client, "POST", "/api/watchlist",
                "{\"symbol\":\"600000.SH\"}");
        assertThat(add.get("status").asInt()).isEqualTo(200);
        var res = Api.call(port, client, "POST", "/api/watchlist/prepare",
                "{\"symbols\":[\"600000.SH\"]}");
        assertThat(res.get("status").asInt()).isEqualTo(200);
        var first = res.at("/body/results/0");
        assertThat(first.path("symbol").asText()).isEqualTo("600000.SH");
        assertThat(first.path("status").asText())
                .as("无密钥+空库不可能 ready；只能是通道失败或如实无数据")
                .isIn("failed", "no_data");
        assertThat(first.path("message").asText()).isNotBlank();
    }

    // ── pipeline/adj-factor/run：job 形状（空清单下异步即败，不触网） ──

    @Test
    void adjFactorRunReturnsJobShape() throws Exception {
        var res = Api.call(port, client, "POST", "/api/pipeline/adj-factor/run", "{}");
        assertThat(res.get("status").asInt()).isEqualTo(200);
        assertThat(res.at("/body/job_id").asText()).isNotBlank();
        assertThat(res.get("body").has("reused")).isTrue();
    }
}
