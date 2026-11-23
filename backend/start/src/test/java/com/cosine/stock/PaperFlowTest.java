package com.cosine.stock;

import com.cosine.stock.app.paper.PaperAccountStore;
import com.cosine.stock.app.paper.PaperOrderExe;
import com.cosine.stock.app.paper.PaperRules;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.testsupport.Api;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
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
 * 模拟盘 FlowTest（票07；16 端点契约面 + 零造数断言）。
 *
 * <p>用例有共享数据面（账户目录 / 原始日K parquet），@Order 串行固化状态序；
 * 原始行情用 ParquetKlineRepository bean 直播种（kline_daily 分区 parquet），
 * 结算走 settleDay 真路径（同 GuardianFlowTest awaitRun 模式的同步直调）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@Testcontainers
class PaperFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("paper-s1");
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

    @Autowired
    ParquetKlineRepository klines;

    @Autowired
    @Qualifier("parquetEtfKlineRepository")
    ParquetKlineRepository etfKlines;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "apaper");
    }

    // ── 票07 契约面 ──

    @Test
    @Order(1)
    void overviewBeforeInitIsHonestEmpty() throws Exception {
        var res = Api.call(port, client, "GET", "/api/paper/overview");
        assertThat(res.get("status").asInt()).isEqualTo(200);
        assertThat(res.at("/body/initialized").asBoolean()).isFalse();
        assertThat(res.at("/body/account_id").asText()).isEqualTo("default");
        // 空账户族诚实空形
        assertThat(Api.call(port, client, "GET", "/api/paper/trades")
                .at("/body/fills").isArray()).isTrue();
        assertThat(Api.call(port, client, "GET", "/api/paper/nav")
                .at("/body/nav").isArray()).isTrue();
        // stats 裸对象 + null 面（无回合/净值不补零）
        var stats = Api.call(port, client, "GET", "/api/paper/stats");
        assertThat(stats.at("/body/rounds").asInt()).isZero();
        assertThat(stats.at("/body/profit_loss_ratio").isNull()).isTrue();
        assertThat(stats.at("/body/max_drawdown").isNull()).isTrue();
        assertThat(Api.call(port, client, "GET", "/api/paper/rounds")
                .at("/body/rounds").isArray()).isTrue();
        assertThat(Api.call(port, client, "GET", "/api/paper/positions")
                .at("/body/initialized").asBoolean()).isFalse();
        // compare 空壳排除（无账户 → 空行）
        assertThat(Api.call(port, client, "GET", "/api/paper/compare")
                .at("/body/accounts").isArray()).isTrue();
    }

    @Test
    @Order(2)
    void accountLifecycleValidationAndIdempotency() throws Exception {
        // 非正现金 400
        assertThat(Api.call(port, client, "POST", "/api/paper/account",
                "{\"initial_cash\":0}").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/paper/account",
                "{\"initial_cash\":-5}").get("status").asInt()).isEqualTo(400);
        // 建户 + 幂等第二次不覆盖
        var first = Api.call(port, client, "POST", "/api/paper/account",
                "{\"initial_cash\":1000000,\"name\":\"主账户\"}");
        assertThat(first.get("status").asInt()).isEqualTo(200);
        assertThat(first.at("/body/account/cash").asDouble()).isEqualTo(1_000_000.0);
        var second = Api.call(port, client, "POST", "/api/paper/account",
                "{\"initial_cash\":2000000,\"name\":\"改了名\"}");
        assertThat(second.at("/body/account/cash").asDouble()).isEqualTo(1_000_000.0);
        assertThat(second.at("/body/account/name").asText()).isEqualTo("主账户");
        // 非法账户 id（含 ../ 逃逸）400
        assertThat(Api.call(port, client, "GET", "/api/paper/overview?account=../x")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "GET", "/api/paper/overview?account=" + "a".repeat(33))
                .get("status").asInt()).isEqualTo(400);
        // GET /account 形状 + 不存在 → account null
        var got = Api.call(port, client, "GET", "/api/paper/account");
        assertThat(got.at("/body/account/id").asText()).isEqualTo("default");
        var missing = Api.call(port, client, "GET", "/api/paper/account?account=nope");
        assertThat(missing.get("status").asInt()).isEqualTo(200);
        assertThat(missing.at("/body/account").isNull()).isTrue();
    }

    @Test
    @Order(3)
    void orderGatesWithRealParquetPrice() throws Exception {
        seedBar("600519.SH", today(), 9.8, 10.0);
        // qty 非 100 倍数 / side 非法 / qty+amount 双给 / 双缺
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"buy\",\"qty\":150,\"ref_price\":10}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"hold\",\"qty\":100,\"ref_price\":10}")
                .get("status").asInt()).isEqualTo(400);
        // qty+amount 双给：qty 优先（上游 create_order 同语义，非错误）
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"buy\",\"qty\":100,\"amount\":1000,\"ref_price\":10}")
                .get("status").asInt()).isEqualTo(200);
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"buy\"}")
                .get("status").asInt()).isEqualTo(400);
        // amount 模式折算（200000/1500 → 100 股；ETF 即时单转 next_open）
        seedBar("510300.SH", today(), 1480.0, 1500.0);
        var etf = Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"510300.SH\",\"side\":\"buy\",\"amount\":200000}");
        assertThat(etf.get("status").asInt()).isEqualTo(200);
        assertThat(etf.at("/body/order/qty").asInt()).isEqualTo(100);
        assertThat(etf.at("/body/order/order_type").asText()).isEqualTo("next_open");
        assertThat(etf.at("/body/order/status").asText()).isEqualTo("pending");
        // ref_price 缺省取最新分区 raw close（600519 分区在位 → 不 400）
        var ok = Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"buy\",\"qty\":100,\"order_type\":\"close\"}");
        assertThat(ok.get("status").asInt()).isEqualTo(200);
        String orderId = ok.at("/body/order/id").asText();
        // 无行情：amount 模式 → 400 具名（不造数）；qty 模式可建单（预检跳过，settle 兜底）
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"000001.SZ\",\"side\":\"buy\",\"amount\":100000}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"000001.SZ\",\"side\":\"buy\",\"qty\":100,\"order_type\":\"close\"}")
                .get("status").asInt()).isEqualTo(200);
        // 超额现金 400（买 1e7 手 @10）
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"buy\",\"qty\":100000000,\"ref_price\":10}")
                .get("status").asInt()).isEqualTo(400);
        // 无持仓卖 400
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"sell\",\"qty\":100,\"ref_price\":10}")
                .get("status").asInt()).isEqualTo(400);
        // 撤单：pending → cancelled；再撤 400
        var cancel = Api.call(port, client, "DELETE", "/api/paper/orders/" + orderId);
        assertThat(cancel.get("status").asInt()).isEqualTo(200);
        assertThat(cancel.at("/body/order/status").asText()).isEqualTo("cancelled");
        assertThat(Api.call(port, client, "DELETE", "/api/paper/orders/" + orderId)
                .get("status").asInt()).isEqualTo(400);
        // orders 列表（created_at 降序）
        var list = Api.call(port, client, "GET", "/api/paper/orders");
        assertThat(list.at("/body/orders").size()).isGreaterThanOrEqualTo(2);
        // 状态过滤
        assertThat(Api.call(port, client, "GET", "/api/paper/orders?status=cancelled")
                .at("/body/orders").size()).isEqualTo(1);
    }

    @Test
    @Order(4)
    void settleFillT1AndLedgerShapes() throws Exception {
        String day = today();
        // seed 的 close 单已撤；重新下一张 close 单（14:00 前不可控——直接以 created_at=now，
        // 若当前北京时刻已过 15:00，本用例改验「时间闸留 pending」的诚实面）
        seedBar("600519.SH", day, 9.8, 10.0);
        var buy = Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"buy\",\"qty\":100,\"order_type\":\"close\"}");
        assertThat(buy.get("status").asInt()).isEqualTo(200);
        int settledFirst = settleAll(day);
        // 结算后订单面二态之一：filled（未过价印时刻）或 pending（过了 15:00，无前视成交）。
        // 不断言全局成交计数——Order(3) 遗留挂单可能在 CI 时刻同时成交（价印闸随
        // 墙上时钟变化），只断言本订单自身状态与账本形状。
        String buyId = buy.at("/body/order/id").asText();
        var detail = Api.call(port, client, "GET", "/api/paper/orders")
                .at("/body/orders");
        String status = null;
        for (var o : detail) {
            if (buyId.equals(o.path("id").asText())) {
                status = o.path("status").asText();
            }
        }
        assertThat(status).isIn("filled", "pending");
        if ("filled".equals(status)) {
            assertThat(settledFirst).isGreaterThanOrEqualTo(1);
            // 成交面：T+1 当日不可卖（今日买 → available_qty=0 现算口径）
            var holdings = Api.call(port, client, "GET", "/api/paper/positions")
                    .at("/body/holdings");
            boolean found = false;
            for (var h : holdings) {
                if ("600519.SH".equals(h.path("symbol").asText())) {
                    found = true;
                    assertThat(h.path("available_qty").asInt()).isEqualTo(0);
                }
            }
            assertThat(found).isTrue();
            // trades 台账：按本订单 id 定位 fill 行（不依赖全局顺序）
            var fills = Api.call(port, client, "GET", "/api/paper/trades").at("/body/fills");
            boolean fillFound = false;
            for (var f : fills) {
                if (buyId.equals(f.path("order_id").asText())) {
                    fillFound = true;
                    assertThat(f.path("kind").asText()).isEqualTo("fill");
                    assertThat(f.path("side").asText()).isEqualTo("buy");
                }
            }
            assertThat(fillFound).isTrue();
            assertThat(Api.call(port, client, "GET", "/api/paper/nav")
                    .at("/body/nav/0/nav").isNumber()).isTrue();
            // NAV 行 benchmark_close 无真实 000300.SH 行 → 键缺席（零造数）
            assertThat(Api.call(port, client, "GET", "/api/paper/nav")
                    .at("/body/nav/0").has("benchmark_close")).isFalse();
        }
        // 幂等：再次结算不重复成交
        assertThat(settleAll(day)).isZero();
    }

    @Test
    @Order(5)
    void settingsFreezeAndDeleteFailClosed() throws Exception {
        // settings 部分合并 + 范围外 400
        var settings = Api.call(port, client, "POST", "/api/paper/settings",
                "{\"slippage_bps\":10,\"queue_limit_orders\":true}");
        assertThat(settings.get("status").asInt()).isEqualTo(200);
        assertThat(settings.at("/body/account/slippage_bps").asDouble()).isEqualTo(10.0);
        assertThat(settings.at("/body/account/queue_limit_orders").asBoolean()).isTrue();
        assertThat(settings.at("/body/account/commission_pct").asDouble()).isEqualTo(0.00025);
        assertThat(Api.call(port, client, "POST", "/api/paper/settings",
                "{\"slippage_bps\":500}").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/paper/settings",
                "{\"commission_pct\":0.02}").get("status").asInt()).isEqualTo(400);
        // freeze 阻断建单 / 解冻恢复
        assertThat(Api.call(port, client, "POST", "/api/paper/freeze?frozen=true")
                .at("/body/account/status").asText()).isEqualTo("frozen");
        assertThat(Api.call(port, client, "POST", "/api/paper/orders",
                "{\"symbol\":\"600519.SH\",\"side\":\"buy\",\"qty\":100,\"ref_price\":10}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/paper/freeze?frozen=false")
                .at("/body/account/status").asText()).isEqualTo("active");
        // delete fail-closed：挂单/持仓非空 → 400 文案含 force；force=true 全删 → 404 再删
        var del = Api.call(port, client, "DELETE", "/api/paper/account");
        assertThat(del.get("status").asInt()).isEqualTo(400);
        assertThat(del.at("/body/errMessage").asText()).contains("force");
        var forced = Api.call(port, client, "DELETE", "/api/paper/account?force=true");
        assertThat(forced.get("status").asInt()).isEqualTo(200);
        assertThat(forced.at("/body/ok").asBoolean()).isTrue();
        assertThat(Api.call(port, client, "DELETE", "/api/paper/account")
                .get("status").asInt()).isEqualTo(404);
    }

    @Test
    @Order(6)
    void autoRulesCrudArenaAndExecReject() throws Exception {
        // 规则校验 400 / CRUD / enabled 404
        assertThat(Api.call(port, client, "POST", "/api/paper/auto_rules",
                "{\"name\":\"\",\"match_kind\":\"strategy\",\"match_id\":\"s1\",\"size_value\":100}")
                .get("status").asInt()).isEqualTo(400);
        // 账户已在 Order(5) 强删——先重建
        Api.call(port, client, "POST", "/api/paper/account", "{\"initial_cash\":1000000}");
        var rule = Api.call(port, client, "POST", "/api/paper/auto_rules",
                "{\"name\":\"跟单\",\"match_kind\":\"strategy\",\"match_id\":\"s1\",\"side\":\"auto\",\"size_value\":10,\"size_mode\":\"pct_equity\"}");
        assertThat(rule.get("status").asInt()).isEqualTo(200);
        String ruleId = rule.at("/body/rule/id").asText();
        assertThat(ruleId).startsWith("arule_");
        // M91：GET 列表面此前零覆盖（只测了写面 enabled/delete）——规则建好后
        // 列表须含它（列表与写面同一 owner 桶，串台/漏写都会在此暴露）。
        var listed = Api.call(port, client, "GET", "/api/paper/auto_rules");
        assertThat(listed.get("status").asInt()).isEqualTo(200);
        assertThat(listed.at("/body/rules").isArray()).isTrue();
        assertThat(listed.at("/body/rules").toString()).contains(ruleId);
        assertThat(Api.call(port, client, "POST", "/api/paper/auto_rules/" + ruleId + "/enabled?enabled=false")
                .at("/body/rule/enabled").asBoolean()).isFalse();
        assertThat(Api.call(port, client, "POST", "/api/paper/auto_rules/arule_missing/enabled?enabled=true")
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, client, "DELETE", "/api/paper/auto_rules/arule_missing")
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, client, "DELETE", "/api/paper/auto_rules/" + ruleId)
                .get("status").asInt()).isEqualTo(200);
        // arena：0/21 源 400；坏规则零写入；合法两源
        assertThat(Api.call(port, client, "POST", "/api/paper/arena/batch_create",
                "{\"initial_cash\":1000000,\"sources\":[]}").get("status").asInt()).isEqualTo(400);
        StringBuilder twentyOne = new StringBuilder();
        for (int i = 0; i < 21; i++) {
            if (i > 0) {
                twentyOne.append(',');
            }
            twentyOne.append("{\"match_kind\":\"strategy\",\"match_id\":\"s").append(i).append("\",\"size_value\":10}");
        }
        assertThat(Api.call(port, client, "POST", "/api/paper/arena/batch_create",
                "{\"initial_cash\":1000000,\"sources\":[" + twentyOne + "]}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/paper/arena/batch_create",
                "{\"initial_cash\":1000000,\"sources\":[{\"match_kind\":\"strategy\",\"match_id\":\"s1\",\"size_value\":10},{\"match_kind\":\"strategy\",\"match_id\":\"s2\",\"size_value\":0}]}")
                .get("status").asInt()).isEqualTo(400);
        var arena = Api.call(port, client, "POST", "/api/paper/arena/batch_create",
                "{\"initial_cash\":1000000,\"name_prefix\":\"第一期-\",\"sources\":[{\"name\":\"双均线\",\"match_kind\":\"strategy\",\"match_id\":\"s1\",\"size_value\":10},{\"match_kind\":\"rule\",\"match_id\":\"r9\"}]}");
        assertThat(arena.get("status").asInt()).isEqualTo(200);
        assertThat(arena.at("/body/created").size()).isEqualTo(2);
        assertThat(arena.at("/body/created/0/account").asText()).startsWith("arena_");
        assertThat(arena.at("/body/created/0/name").asText()).isEqualTo("第一期-双均线");
        // compare 出现 arena 行（26 键形状 + 壳账户排除）
        var compare = Api.call(port, client, "GET", "/api/paper/compare");
        assertThat(compare.at("/body/accounts").size()).isGreaterThanOrEqualTo(2);
        assertThat(compare.at("/body/accounts/0").has("day_change_pct")).isTrue();
        assertThat(compare.at("/body/accounts/0").has("auto_rules")).isTrue();
        assertThat(compare.at("/body/accounts/0/estimating").asBoolean()).isFalse();   // 无当日快照 → 诚实 false
        // 执行通道真做后（.scratch/paper-exec/）：形状面健康（详情见 PaperExecutionFlowTest）
        assertThat(Api.call(port, client, "GET", "/api/custom/paper-execution/bindings")
                .get("status").asInt()).isEqualTo(200);
        assertThat(Api.call(port, client, "GET", "/api/custom/paper-execution/state?account=arena_missing")
                .get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(7)
    void accountsListAndUserIsolation() throws Exception {
        // DORMANT accounts GET 有实现（API parity）
        var accounts = Api.call(port, client, "GET", "/api/paper/accounts");
        assertThat(accounts.get("status").asInt()).isEqualTo(200);
        assertThat(accounts.at("/body/accounts").size()).isGreaterThanOrEqualTo(2);
        // 第二用户同名账户互不可见（隔离纪律）
        HttpClient other = Api.loginClient(port, "bpaper");
        assertThat(Api.call(port, other, "GET", "/api/paper/overview")
                .at("/body/initialized").asBoolean()).isFalse();
        Api.call(port, other, "POST", "/api/paper/account", "{\"initial_cash\":500}");
        assertThat(Api.call(port, other, "GET", "/api/paper/overview")
                .at("/body/initial_cash").asDouble()).isEqualTo(500.0);
        assertThat(Api.call(port, client, "GET", "/api/paper/overview")
                .at("/body/initial_cash").asDouble()).isEqualTo(1_000_000.0);
    }

    /**
     * M91：{@code POST /api/paper/rebuild} 此前零覆盖——按台账重放持仓投影。
     * 两半都要锁：账户不存在 → 400（诚实拒绝，不静默建空账户）；账户在 → 200 +
     * {@code symbols} 计数（0 也是合法值：无成交则无持仓，不补零不造数）。
     */
    @Test
    @Order(8)
    void rebuildRejectsMissingAccountAndCountsPositions() throws Exception {
        var missing = Api.call(port, client, "POST", "/api/paper/rebuild?account=rebuild_missing");
        assertThat(missing.get("status").asInt()).isEqualTo(400);
        assertThat(missing.at("/body/errMessage").asText()).contains("尚未创建");

        var ok = Api.call(port, client, "POST", "/api/paper/rebuild?account=default");
        assertThat(ok.get("status").asInt()).isEqualTo(200);
        assertThat(ok.at("/body/symbols").isNumber()).isTrue();
        assertThat(ok.at("/body/symbols").asInt()).isGreaterThanOrEqualTo(0);
    }

    // ── helpers ──

    @Autowired
    PaperAccountStore paperStore;

    @Autowired
    PaperOrderExe paperOrders;

    /** 结算直调 bean（结算无 HTTP 面——上游也是管道内部阶段；真路径同款）。 */
    private int settleAll(String day) {
        int filled = 0;
        for (Long userId : paperStore.listUserIds()) {
            for (String accountId : paperStore.listAccountIds(userId)) {
                var summary = paperOrders.settleDay(userId, day, accountId);
                filled += summary.get("filled") instanceof Number n ? n.intValue() : 0;
            }
        }
        return filled;
    }

    private static String today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
    }

    private void seedBar(String symbol, String day, double open, double close) {
        var row = new KlineRow(
                symbol, LocalDate.parse(day), open, open, close, close, 1000.0, 1_000_000.0);
        // 按 asset_type 落对应库（etf → kline_etf_daily，stock → kline_daily）
        ("etf".equals(PaperRules.assetTypeOf(symbol))
                ? etfKlines : klines).upsert(List.of(row));
    }
}
