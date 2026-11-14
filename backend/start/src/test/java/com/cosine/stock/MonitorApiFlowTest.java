package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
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
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票 M3-03）：monitor-rules 族 HTTP 端到端（api-contract §2.7）——
 * CRUD 形状（{rules}/{ok,rule}/{ok}/{ok,generated}）、options 全形状（含未接线
 * 项空集不臆造）、校验 400 矩阵（MONITOR-001 系逐码断言）、runtime_warning
 * 触发面（sector/truth 文案稳定；volume_delta 已可评估撤声明（票 M3-06）；watchlist_group 绑定分组删除后
 * 动态告警）、upsert 保留 created_at、seed 幂等（固定 demo id，重复调用不重复）、
 * 未登录 401、A/B 用户数据严格隔离（跨用户 DELETE 400）、per-user 上限
 * （app.monitor.max-rules-per-user=20，超限 MONITOR-009；上限值经测试属性注入）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MonitorApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    /** 与 seed 模板数保持一致（seed 幂等/覆盖面断言用）。 */
    static final int SEED_COUNT = 9;
    /** app.monitor.max-rules-per-user 测试注入值（上限测试用独立用户跑满）。 */
    static final int MAX_RULES = 20;

    static final String SECTOR_WARNING =
            "板块数据面未接入 (THS 板块目录/成分未同步), 规则已保存但当前不会评估触发";
    // 票06 起 volume_delta 已接入引擎评估（盘快照差分窗口面），票03 时代的
    // VD_WARNING 静态声明撤销——volume_delta 规则不再携带 runtime_warning。
    // checkpoint §二十一后日频 signal_/csg_ truth 已接线（builtin registry /
    // 用户信号库声明式求值）→ 日频个股 truth 不再警；分时穿越列与 market 型
    // truth 仍未求值面保警。
    static final String INTRADAY_WARNING =
            "分时信号列数据面未接入, op=truth 条件当前不会满足";
    static final String MARKET_TRUTH_WARNING =
            "市场行无信号列求值面 (market 类型 truth 条件当前不会满足)";
    static final String GROUP_DELETED_WARNING =
            "绑定的自选分组已删除, 规则已暂停监控, 编辑可重新选择";

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("monitor-s1-data");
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
        registry.add("app.monitor.max-rules-per-user", () -> String.valueOf(MAX_RULES));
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

    HttpClient alice;
    HttpClient bob;
    HttpClient carol;

    @BeforeAll
    void login() throws Exception {
        alice = Api.loginClient(port, "malice");
        bob = Api.loginClient(port, "mbob");
        carol = Api.loginClient(port, "mcarol");
    }

    JsonNode ruleOf(JsonNode resp, String id) {
        for (JsonNode rule : resp.at("/body/rules")) {
            if (id.equals(rule.get("id").asText())) {
                return rule;
            }
        }
        return null;
    }

    List<String> idsOf(JsonNode resp) {
        List<String> out = new ArrayList<>();
        resp.at("/body/rules").forEach(r -> out.add(r.get("id").asText()));
        return out;
    }

    // ------------------------------------------------------------- 鉴权 + 空态

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET", "/api/monitor-rules", null).get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "GET", "/api/monitor-rules/options", null).get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "POST", "/api/monitor-rules", "{\"name\":\"x\"}")
                .get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "DELETE", "/api/monitor-rules/some_id", null).get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "POST", "/api/monitor-rules/seed", null).get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void optionsShapeMinimalRealSet() throws Exception {
        // 信号选项夹具（checkpoint §二十六）：走真实 save 面——alice 信号库
        // 一枚启用一枚禁用（禁用不出选项，含 ai/iterate 草稿语义）
        assertThat(Api.call(port, alice, "POST", "/api/custom-signals", """
                {"id":"test_on","name":"测试启用信号","kind":"entry","enabled":true,
                 "conditions":[{"left":"change_pct","op":">","right":"3"}]}
                """).get("status").asInt()).isEqualTo(200);
        assertThat(Api.call(port, alice, "POST", "/api/custom-signals", """
                {"id":"test_off","name":"测试禁用信号","kind":"entry","enabled":false,
                 "conditions":[{"left":"close","op":">","right":"10"}]}
                """).get("status").asInt()).isEqualTo(200);
        JsonNode resp = Api.call(port, alice, "GET", "/api/monitor-rules/options", null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");

        // 全形状键（vendored api.ts L961-978 MonitorRuleOptions）
        assertThat(body.has("threshold_fields")).isTrue();
        assertThat(body.has("builtin_signals")).isTrue();
        assertThat(body.has("custom_signals")).isTrue();
        assertThat(body.has("operators")).isTrue();
        assertThat(body.has("types")).isTrue();
        assertThat(body.has("scopes")).isTrue();
        assertThat(body.has("logics")).isTrue();
        assertThat(body.has("severities")).isTrue();
        assertThat(body.has("directions")).isTrue();
        assertThat(body.has("intraday_signal_support")).isTrue();
        assertThat(body.has("sector_targets")).isTrue();

        // threshold_fields = 本仓 M2 指标真实面（含 change_pct/close/rsi_14，含标签；
        // 票06 追加市场级指标列 market_*）
        List<String> fieldKeys = new ArrayList<>();
        body.at("/threshold_fields").forEach(f -> fieldKeys.add(f.get("key").asText()));
        assertThat(fieldKeys).contains("close", "change_pct", "rsi_14", "ma5", "consecutive_limit_ups",
                "market_temperature", "market_breadth_above_ma20_ratio");
        assertThat(fieldKeys).doesNotContain("deviate_3d", "ema5", "momentum_20d", "high_60d");
        body.at("/threshold_fields").forEach(f -> assertThat(f.get("label").isTextual()).isTrue());

        // 信号选项（checkpoint §二十六）：builtin = registry 可求值策略
        // （key = truth 求值字段名 signal_<id>）；custom = 当前用户信号库
        // enabled!=false（key = csg_<id>；禁用/草稿不出选项）
        List<String> builtinKeys = new ArrayList<>();
        body.at("/builtin_signals").forEach(s -> {
            builtinKeys.add(s.get("key").asText());
            assertThat(s.get("label").isTextual()).isTrue();
        });
        assertThat(builtinKeys).contains("signal_consecutive_limit_ups", "signal_ma_golden_cross");
        assertThat(builtinKeys).doesNotContain("signal_factor_rank_research");
        List<String> customKeys = new ArrayList<>();
        body.at("/custom_signals").forEach(s -> {
            customKeys.add(s.get("key").asText());
            assertThat(s.get("label").isTextual()).isTrue();
        });
        assertThat(customKeys).containsExactly("csg_csg_test_on");
        assertThat(body.at("/intraday_signal_support/available").asBoolean()).isFalse();
        assertThat(body.at("/intraday_signal_support/source").isNull()).isTrue();
        assertThat(body.at("/intraday_signal_support/max_symbols").asInt()).isZero();
        assertThat(body.at("/intraday_signal_support/reason").asText()).isEqualTo("本地分钟K数据面未接入");
        assertThat(body.at("/sector_targets/index").size()).isZero();
        assertThat(body.at("/sector_targets/concept").size()).isZero();
        assertThat(body.at("/sector_targets/industry").size()).isZero();

        // 枚举全集（types 8 项镜像 TSP 表单集，不含 ladder；directions 3 项）
        List<String> types = new ArrayList<>();
        body.at("/types").forEach(t -> types.add(t.get("key").asText()));
        assertThat(types).containsExactly("signal", "price", "market", "strategy",
                "abnormal", "sector", "volume_delta", "date");
        List<String> scopes = new ArrayList<>();
        body.at("/scopes").forEach(t -> scopes.add(t.get("key").asText()));
        assertThat(scopes).containsExactly("symbols", "watchlist_group", "all", "sector");
        assertThat(body.at("/operators").toString())
                .isEqualTo("[\">\",\">=\",\"<\",\"<=\",\"==\",\"!=\"]");
        List<String> logics = new ArrayList<>();
        body.at("/logics").forEach(t -> logics.add(t.get("key").asText()));
        assertThat(logics).containsExactly("and", "or");
        List<String> severities = new ArrayList<>();
        body.at("/severities").forEach(t -> severities.add(t.get("key").asText()));
        assertThat(severities).containsExactly("info", "warn", "critical");
        List<String> directions = new ArrayList<>();
        body.at("/directions").forEach(t -> directions.add(t.get("key").asText()));
        assertThat(directions).containsExactly("entry", "exit", "both");
    }

    @Test
    @Order(3)
    void emptyListForNewUser() throws Exception {
        JsonNode list = Api.call(port, alice, "GET", "/api/monitor-rules", null);
        assertThat(list.get("status").asInt()).isEqualTo(200);
        assertThat(list.at("/body/rules").size()).isZero();
    }

    // ------------------------------------------------------------- CRUD + upsert

    /** 契约全字段 signal 规则（HTTP 面 jsonb 保真；数值取 jsonb 往返稳定形态）。 */
    static String fatSignalRule(String id) {
        return """
                {
                  "id": "%s",
                  "name": "全字段往返",
                  "enabled": true,
                  "type": "signal",
                  "asset_type": "etf",
                  "scope": "symbols",
                  "symbols": ["600519.SH", "000001.SZ"],
                  "group_id": null,
                  "sector": null,
                  "sector_kind": null,
                  "sector_targets": [],
                  "sector_trigger": "change_pct",
                  "threshold_pct": 2.5,
                  "window_minutes": 5,
                  "strategy_id": null,
                  "direction": "both",
                  "conditions": [
                    {"field": "change_pct", "op": "<", "value": 0.05},
                    {"field": "rsi_14", "op": ">=", "value": 30}
                  ],
                  "logic": "or",
                  "cooldown_seconds": 1800,
                  "message": "全字段保真消息",
                  "webhook_url": "https://example.com/hook",
                  "webhook_enabled": true,
                  "webhook_channels": ["feishu", "email"],
                  "metric": "sealed_vol",
                  "threshold": 5000000,
                  "threshold_volume": 8000,
                  "threshold_amount": 500000,
                  "basic_filter": {"price_min": 3, "price_max": 300, "market_cap_min": 100000000,
                                   "amount_min": 20000000, "exclude_st": true},
                  "remind_date": "2026-10-01",
                  "lead_days": 2,
                  "lot_id": "lot_42",
                  "abnormal_window": "10d"
                }
                """.formatted(id);
    }

    @Test
    @Order(4)
    void createRoundTripUpsertAndDelete() throws Exception {
        // 建带显式 id 的全字段规则：响应形状 {ok, rule}，回带 id/created_at，无 runtime_warning
        JsonNode created = Api.call(port, alice, "POST", "/api/monitor-rules", fatSignalRule("rule_rt_full"));
        assertThat(created.get("status").asInt()).isEqualTo(200);
        assertThat(created.at("/body/ok").asBoolean()).isTrue();
        JsonNode rule = created.at("/body/rule");
        assertThat(rule.get("id").asText()).isEqualTo("rule_rt_full");
        assertThat(rule.get("created_at").isTextual()).isTrue();
        assertThat(rule.has("runtime_warning")).isFalse();
        // 规范化缺省补全（normalize 镜像 TSP）
        assertThat(rule.get("asset_type").asText()).isEqualTo("etf");
        assertThat(rule.get("logic").asText()).isEqualTo("or");
        assertThat(rule.at("/conditions/0/value").asDouble()).isEqualTo(0.05);
        assertThat(rule.at("/webhook_channels").size()).isEqualTo(2);
        assertThat(rule.has("score_min")).isFalse();   // 非 strategy 类型清残留（normalize 镜像）
        assertThat(rule.has("notify_events")).isFalse();

        // GET 列表：jsonb 完整保真逐键回读（§2.7 形状）
        JsonNode list = Api.call(port, alice, "GET", "/api/monitor-rules", null);
        JsonNode loaded = ruleOf(list, "rule_rt_full");
        assertThat(loaded).isNotNull();
        assertThat(loaded.get("name").asText()).isEqualTo("全字段往返");
        assertThat(loaded.get("enabled").asBoolean()).isTrue();
        assertThat(loaded.get("type").asText()).isEqualTo("signal");
        assertThat(loaded.get("asset_type").asText()).isEqualTo("etf");
        assertThat(loaded.get("scope").asText()).isEqualTo("symbols");
        assertThat(loaded.at("/symbols").size()).isEqualTo(2);
        assertThat(loaded.at("/symbols/0").asText()).isEqualTo("600519.SH");
        assertThat(loaded.at("/conditions").size()).isEqualTo(2);
        assertThat(loaded.at("/conditions/1/field").asText()).isEqualTo("rsi_14");
        assertThat(loaded.at("/conditions/1/op").asText()).isEqualTo(">=");
        assertThat(loaded.at("/conditions/1/value").asInt()).isEqualTo(30);
        assertThat(loaded.get("logic").asText()).isEqualTo("or");
        assertThat(loaded.get("cooldown_seconds").asInt()).isEqualTo(1800);
        assertThat(loaded.get("message").asText()).isEqualTo("全字段保真消息");
        assertThat(loaded.get("webhook_url").asText()).isEqualTo("https://example.com/hook");
        assertThat(loaded.get("webhook_enabled").asBoolean()).isTrue();
        assertThat(loaded.get("metric").asText()).isEqualTo("sealed_vol");
        assertThat(loaded.get("threshold").asInt()).isEqualTo(5000000);
        assertThat(loaded.at("/basic_filter/price_min").asInt()).isEqualTo(3);
        assertThat(loaded.at("/basic_filter/exclude_st").asBoolean()).isTrue();
        assertThat(loaded.get("remind_date").asText()).isEqualTo("2026-10-01");
        assertThat(loaded.get("lead_days").asInt()).isEqualTo(2);
        assertThat(loaded.get("lot_id").asText()).isEqualTo("lot_42");
        assertThat(loaded.get("abnormal_window").asText()).isEqualTo("10d");
        assertThat(loaded.has("runtime_warning")).isFalse();
        String createdAt = loaded.get("created_at").asText();

        // upsert（同 id 覆盖：vendored 编辑弹窗语义）：改名/停用/改冷却，created_at 不变
        JsonNode updated = Api.call(port, alice, "POST", "/api/monitor-rules",
                fatSignalRule("rule_rt_full")
                        .replace("全字段往返", "改名保真消息")
                        .replace("全字段保真消息", "改名保真消息")
                        .replace("\"enabled\": true", "\"enabled\": false")
                        .replace("\"cooldown_seconds\": 1800", "\"cooldown_seconds\": 60"));
        assertThat(updated.get("status").asInt()).isEqualTo(200);
        assertThat(updated.at("/body/rule/name").asText()).isEqualTo("改名保真消息");
        assertThat(updated.at("/body/rule/enabled").asBoolean()).isFalse();
        assertThat(updated.at("/body/rule/created_at").asText()).isEqualTo(createdAt);

        JsonNode afterUpsert = Api.call(port, alice, "GET", "/api/monitor-rules", null);
        assertThat(idsOf(afterUpsert)).containsExactly("rule_rt_full");

        // 缺省 id → 服务端 uuid hex 生成（TSP ID_RE 形态）
        JsonNode anonId = Api.call(port, alice, "POST", "/api/monitor-rules", """
                {"name":"服务端生成id","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":10}]}
                """);
        assertThat(anonId.get("status").asInt()).isEqualTo(200);
        String generatedId = anonId.at("/body/rule/id").asText();
        assertThat(generatedId).matches("^[a-z0-9_]{1,40}$");
        assertThat(idsOf(Api.call(port, alice, "GET", "/api/monitor-rules", null)))
                .containsExactly(generatedId, "rule_rt_full");   // created_at 倒序

        // DELETE：{ok:true}；再次 DELETE 未知 id → 400 MONITOR-010
        JsonNode deleted = Api.call(port, alice, "DELETE", "/api/monitor-rules/" + generatedId, null);
        assertThat(deleted.get("status").asInt()).isEqualTo(200);
        assertThat(deleted.at("/body/ok").asBoolean()).isTrue();
        JsonNode ghost = Api.call(port, alice, "DELETE", "/api/monitor-rules/" + generatedId, null);
        assertThat(ghost.get("status").asInt()).isEqualTo(400);
        assertThat(ghost.at("/body/errCode").asText()).isEqualTo("MONITOR-010");
        assertThat(Api.call(port, alice, "DELETE", "/api/monitor-rules/BADID", null)
                .at("/body/errCode").asText()).isEqualTo("MONITOR-001");
    }

    // ------------------------------------------------------------- 校验 400 矩阵

    @Test
    @Order(5)
    void validationFailClosedMatrix() throws Exception {
        long before = idsOf(Api.call(port, alice, "GET", "/api/monitor-rules", null)).size();

        // id 非法（ID_RE）
        assertThat(post(fatSignalRule("BAD ID!")).at("/body/errCode").asText()).isEqualTo("MONITOR-001");
        // name 缺失
        assertThat(post("{\"type\":\"price\",\"scope\":\"symbols\",\"symbols\":[\"600519.SH\"],"
                + "\"conditions\":[{\"field\":\"close\",\"op\":\">\",\"value\":1}]}")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-002");
        // type 不在 9 种内
        assertThat(post("""
                {"name":"x","type":"mystery","scope":"symbols","symbols":["600519.SH"],
                 "conditions":[{"field":"close","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-003");
        // scope 不在 4 种内
        assertThat(post("""
                {"name":"x","type":"price","scope":"galaxy","symbols":["600519.SH"],
                 "conditions":[{"field":"close","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-004");
        // scope=symbols 空 symbols
        assertThat(post("""
                {"name":"x","type":"price","scope":"symbols","symbols":[],
                 "conditions":[{"field":"close","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-004");
        // 分时信号仅 scope=symbols
        assertThat(post("""
                {"name":"x","type":"signal","scope":"all",
                 "conditions":[{"field":"signal_intraday_avg_cross_up","op":"truth"}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-004");
        // scope=watchlist_group 缺 group_id
        assertThat(post("""
                {"name":"x","type":"price","scope":"watchlist_group",
                 "conditions":[{"field":"close","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-004");
        // scope=watchlist_group 分组不存在（保存面校验）
        assertThat(post("""
                {"name":"x","type":"price","scope":"watchlist_group","group_id":"999999",
                 "conditions":[{"field":"close","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-004");
        // severity / logic / direction 枚举
        assertThat(post("""
                {"name":"x","type":"price","scope":"symbols","symbols":["600519.SH"],"severity":"loud",
                 "conditions":[{"field":"close","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-005");
        assertThat(post("""
                {"name":"x","type":"price","scope":"symbols","symbols":["600519.SH"],"logic":"xor",
                 "conditions":[{"field":"close","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-005");
        assertThat(post("""
                {"name":"x","type":"strategy","scope":"all","strategy_id":"trend_breakout",
                 "direction":"up","notify_events":["pool_entry"]}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-005");
        // conditions 空 / 缺 op / op 非法 / 字段不在白名单 / 非 truth 缺 value / truth 无信号前缀 / 超 8 条
        assertThat(post("{\"name\":\"x\",\"type\":\"price\",\"scope\":\"symbols\","
                + "\"symbols\":[\"600519.SH\"],\"conditions\":[]}")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-006");
        assertThat(post("""
                {"name":"x","type":"price","scope":"symbols","symbols":["600519.SH"],
                 "conditions":[{"field":"close"}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-006");
        assertThat(post("""
                {"name":"x","type":"price","scope":"symbols","symbols":["600519.SH"],
                 "conditions":[{"field":"close","op":"~=","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-006");
        assertThat(post("""
                {"name":"x","type":"price","scope":"symbols","symbols":["600519.SH"],
                 "conditions":[{"field":"deviate_3d","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-006");
        assertThat(post("""
                {"name":"x","type":"price","scope":"symbols","symbols":["600519.SH"],
                 "conditions":[{"field":"close","op":">"}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-006");
        assertThat(post("""
                {"name":"x","type":"signal","scope":"symbols","symbols":["600519.SH"],
                 "conditions":[{"field":"limit_up_please","op":"truth"}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-006");
        StringBuilder nine = new StringBuilder("[");
        for (int i = 0; i < 9; i++) {
            if (i > 0) {
                nine.append(',');
            }
            nine.append("{\"field\":\"close\",\"op\":\">\",\"value\":").append(i).append('}');
        }
        nine.append(']');
        assertThat(post("{\"name\":\"x\",\"type\":\"price\",\"scope\":\"symbols\","
                + "\"symbols\":[\"600519.SH\"],\"conditions\":" + nine + "}")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-006");
        // cooldown 负数
        assertThat(post("""
                {"name":"x","type":"price","scope":"symbols","symbols":["600519.SH"],"cooldown_seconds":-1,
                 "conditions":[{"field":"close","op":">","value":1}]}""")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-007");
        // strategy：缺 strategy_id / 未知策略 / notify_events 空 / 评分区间倒挂
        assertThat(post("{\"name\":\"x\",\"type\":\"strategy\",\"scope\":\"all\"}")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"strategy","scope":"all","strategy_id":"no_such_strategy"}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"strategy","scope":"all","strategy_id":"trend_breakout",
                 "notify_events":[]}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"strategy","scope":"all","strategy_id":"trend_breakout",
                 "notify_events":["pool_entry"],"score_min":90,"score_max":10}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        // ladder：metric 非法 / threshold 负
        assertThat(post("""
                {"name":"x","type":"ladder","scope":"symbols","symbols":["600519.SH"],
                 "metric":"sealed_price","threshold":10}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"ladder","scope":"symbols","symbols":["600519.SH"],
                 "metric":"sealed_vol","threshold":-5}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        // date：remind_date 缺失/格式错/lead_days 负
        assertThat(post("{\"name\":\"x\",\"type\":\"date\",\"scope\":\"symbols\",\"symbols\":[\"600519.SH\"]}")
                .at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"date","scope":"symbols","symbols":["600519.SH"],
                 "remind_date":"2026/10/01"}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"date","scope":"symbols","symbols":["600519.SH"],
                 "remind_date":"2026-10-01","lead_days":-3}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        // volume_delta：metric 非法被 normalize 矫正为 volume（TSP 同语义）→ 200 而非报错
        JsonNode vdCoerced = post("""
                {"name":"x","type":"volume_delta","scope":"all","metric":"ticks"}
                """);
        assertThat(vdCoerced.get("status").asInt()).isEqualTo(200);
        assertThat(vdCoerced.at("/body/rule/metric").asText()).isEqualTo("volume");
        // 该用例真实落库（normalize 矫正后合法）→ 删除还原计数
        String vdCoercedId = vdCoerced.at("/body/rule/id").asText();
        assertThat(Api.call(port, alice, "DELETE", "/api/monitor-rules/" + vdCoercedId, null)
                .get("status").asInt()).isEqualTo(200);
        // volume_delta：threshold/basic_filter 非法
        assertThat(post("""
                {"name":"x","type":"volume_delta","scope":"all","metric":"amount","threshold_amount":0}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"volume_delta","scope":"all","metric":"amount","threshold_amount":0}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"volume_delta","scope":"all","metric":"volume","threshold_volume":100,
                 "basic_filter":{"not_a_key":1}}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        // sector：kind/targets/trigger/threshold_pct 非法
        assertThat(post("""
                {"name":"x","type":"sector","sector_kind":"galaxy",
                 "sector_targets":[{"key":"881101","kind":"industry","name":"银行"}]}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"sector","sector_kind":"industry","sector_targets":[]}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"sector","sector_kind":"industry",
                 "sector_targets":[{"key":"881101","kind":"index","name":"银行"}]}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"sector","sector_kind":"industry",
                 "sector_targets":[{"key":"881101","kind":"industry","name":"银行"}],
                 "sector_trigger":"volume"}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");
        assertThat(post("""
                {"name":"x","type":"sector","sector_kind":"industry",
                 "sector_targets":[{"key":"881101","kind":"industry","name":"银行"}],
                 "threshold_pct":30}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-008");

        // 全部 400 均未落库
        assertThat(idsOf(Api.call(port, alice, "GET", "/api/monitor-rules", null)).size()).isEqualTo((int) before);
    }

    JsonNode post(String ruleJson) throws Exception {
        return Api.call(port, alice, "POST", "/api/monitor-rules", ruleJson);
    }

    // ------------------------------------------------------------- runtime_warning

    @Test
    @Order(6)
    void runtimeWarningsOnSaveAndRead() throws Exception {
        // scope=sector（type=price）→ 板块数据面声明
        JsonNode sectorScope = post("""
                {"id":"rule_warn_sector_scope","name":"板块作用域","type":"price","scope":"sector",
                 "conditions":[{"field":"close","op":">","value":1}]}
                """);
        assertThat(sectorScope.get("status").asInt()).isEqualTo(200);
        assertThat(sectorScope.at("/body/rule/runtime_warning").asText()).isEqualTo(SECTOR_WARNING);

        // type=volume_delta → 票06 已接入引擎评估：不再携带 runtime_warning
        JsonNode vd = post("""
                {"id":"rule_warn_vd","name":"放量监控","type":"volume_delta","scope":"all",
                 "metric":"volume","threshold_volume":9000}
                """);
        assertThat(vd.get("status").asInt()).isEqualTo(200);
        assertThat(vd.at("/body/rule").has("runtime_warning")).isFalse();
        assertThat(vd.at("/body/rule/cooldown_seconds").asInt()).isEqualTo(300);   // normalize 镜像

        // truth 条件（日频 signal_/csg_）→ checkpoint §二十一已接线：不再携带
        // runtime_warning（未知 id 求值期 fail-closed false，非保存面声明）
        JsonNode truth = post("""
                {"id":"rule_warn_truth","name":"信号监控","type":"signal","scope":"symbols",
                 "symbols":["600519.SH"],
                 "conditions":[{"field":"signal_volume_surge","op":"truth"},{"field":"rsi_14","op":"<","value":30}],
                 "logic":"or"}
                """);
        assertThat(truth.get("status").asInt()).isEqualTo(200);
        assertThat(truth.at("/body/rule").has("runtime_warning")).isFalse();

        // 分时穿越信号列仍未物化 → 保警（INTRADAY_SIGNAL_FIELDS 白名单）
        JsonNode intradayTruth = post("""
                {"id":"rule_warn_intraday","name":"分时信号监控","type":"signal","scope":"symbols",
                 "symbols":["600519.SH"],
                 "conditions":[{"field":"signal_intraday_avg_cross_up","op":"truth"}],
                 "logic":"and"}
                """);
        assertThat(intradayTruth.get("status").asInt()).isEqualTo(200);
        assertThat(intradayTruth.at("/body/rule/runtime_warning").asText()).isEqualTo(INTRADAY_WARNING);

        // 无缺口规则不携带 runtime_warning 键
        JsonNode clean = post("""
                {"id":"rule_no_warn","name":"正常规则","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],
                 "conditions":[{"field":"change_pct","op":"<","value":-0.03}],"severity":"warn"}
                """);
        assertThat(clean.get("status").asInt()).isEqualTo(200);
        assertThat(clean.at("/body/rule").has("runtime_warning")).isFalse();

        // market_* 跨类型引用 → 400（市场级列与个股行字段分面，审查收口：
        // 否则保存成功但条件恒 false 且无任何 warning）
        assertThat(post("""
                {"id":"rule_market_cross","name":"跨界引用","type":"price","scope":"all",
                 "conditions":[{"field":"market_temperature","op":">","value":60}]}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-006");
        assertThat(post("""
                {"id":"rule_market_ind","name":"市场引用个股列","type":"market","scope":"all",
                 "conditions":[{"field":"close","op":">","value":1}]}
                """).at("/body/errCode").asText()).isEqualTo("MONITOR-006");

        // market 规则 + market_* 条件：测试环境无产物 → 动态 warning（app 层读取面）
        JsonNode market = post("""
                {"id":"rule_warn_market","name":"市场监控","type":"market","scope":"all",
                 "conditions":[{"field":"market_temperature","op":">","value":60}]}
                """);
        assertThat(market.get("status").asInt()).isEqualTo(200);
        assertThat(market.at("/body/rule/runtime_warning").asText()).isEqualTo("市场级指标产物未落盘 (盘后管道未产出), 市场规则当前不会评估触发");

        // volume_delta 窗口白名单（审查收口）：7 分钟 → 400（引擎侧不再静默回退）
        assertThat(post("""
                {"id":"rule_vd_badwin","name":"非法窗口","type":"volume_delta",
                 "window_minutes":7,"metric":"volume","threshold_volume":9000}
                """).get("status").asInt()).isEqualTo(400);

        // 读取面同文案（稳定可断言）
        JsonNode list = Api.call(port, alice, "GET", "/api/monitor-rules", null);
        assertThat(ruleOf(list, "rule_warn_sector_scope").at("/runtime_warning").asText()).isEqualTo(SECTOR_WARNING);
        assertThat(ruleOf(list, "rule_warn_vd").has("runtime_warning")).isFalse();
        // 日频 signal_/csg_ truth 已接线（checkpoint §二十一）→ rule_warn_truth 无警
        assertThat(ruleOf(list, "rule_warn_truth").has("runtime_warning")).isFalse();
        assertThat(ruleOf(list, "rule_warn_market").at("/runtime_warning").asText())
                .isEqualTo("市场级指标产物未落盘 (盘后管道未产出), 市场规则当前不会评估触发");
        assertThat(ruleOf(list, "rule_no_warn").has("runtime_warning")).isFalse();
    }

    // ------------------------------------------------------------- 分组绑定动态告警

    @Test
    @Order(7)
    void watchlistGroupBindingLifecycleWarning() throws Exception {
        JsonNode group = Api.call(port, alice, "POST", "/api/watchlist/groups",
                "{\"name\":\"监控分组\",\"color\":\"teal\"}");
        String groupId = group.at("/body/group/id").asText();

        JsonNode created = post("""
                {"id":"rule_group_bound","name":"分组监控","type":"price","scope":"watchlist_group",
                 "group_id":"%s",
                 "conditions":[{"field":"close","op":">","value":1}]}
                """.formatted(groupId));
        assertThat(created.get("status").asInt()).isEqualTo(200);
        assertThat(created.at("/body/rule").has("runtime_warning")).isFalse();   // 绑定有效 → 无告警

        // 分组删除后读取 → 动态告警（TSP 同语义文案）
        assertThat(Api.call(port, alice, "DELETE", "/api/watchlist/groups/" + groupId, null)
                .get("status").asInt()).isEqualTo(200);
        JsonNode list = Api.call(port, alice, "GET", "/api/monitor-rules", null);
        assertThat(ruleOf(list, "rule_group_bound").at("/runtime_warning").asText())
                .isEqualTo(GROUP_DELETED_WARNING);
        // 保存/读取后symbols 被清空（watchlist_group 成员动态来自分组）
        assertThat(ruleOf(list, "rule_group_bound").at("/symbols").size()).isZero();
    }

    // ------------------------------------------------------------- seed

    @Test
    @Order(8)
    void seedCoversTypesAndIsIdempotent() throws Exception {
        long before = idsOf(Api.call(port, alice, "GET", "/api/monitor-rules", null)).size();

        JsonNode seed = Api.call(port, alice, "POST", "/api/monitor-rules/seed", null);
        assertThat(seed.get("status").asInt()).isEqualTo(200);
        assertThat(seed.at("/body/ok").asBoolean()).isTrue();
        assertThat(seed.at("/body/generated").asInt()).isEqualTo(SEED_COUNT);

        JsonNode list = Api.call(port, alice, "GET", "/api/monitor-rules", null);
        assertThat(idsOf(list).size()).isEqualTo(before + SEED_COUNT);
        List<String> ids = idsOf(list);
        for (String id : ids) {
            if (id.startsWith("demo_monitor_")) {
                assertThat(ids.stream().filter(id::equals).count()).isEqualTo(1);
            }
        }
        // 类型覆盖面：signal/price/market/strategy/ladder/date/volume_delta/sector
        List<String> types = new ArrayList<>();
        list.at("/body/rules").forEach(r -> {
            String id = r.get("id").asText();
            if (id.startsWith("demo_monitor_")) {
                types.add(r.get("type").asText());
            }
        });
        assertThat(types).contains("signal", "price", "market", "strategy",
                "ladder", "date", "volume_delta", "sector");
        // scope 覆盖面：symbols + all（sector 类型由 normalize 强制 all）
        assertThat(list.at("/body/rules").toString()).contains("\"scope\":\"all\"");
        assertThat(list.at("/body/rules").toString()).contains("\"scope\":\"symbols\"");

        // 策略演示规则绑定真实注册表策略（引擎票05 可评估）
        JsonNode strategyRule = ruleOf(list, "demo_monitor_strategy_trend");
        assertThat(strategyRule.get("strategy_id").asText()).isEqualTo("trend_breakout");
        assertThat(strategyRule.get("direction").asText()).isEqualTo("entry");
        assertThat(strategyRule.has("runtime_warning")).isFalse();
        // 演示规则的缺口声明（sector 与保存面同文案；vd 票06 已接线无告警；
        // market 型 truth 市场行无求值面保警——checkpoint §二十一后日频个股 truth 已接线）
        assertThat(ruleOf(list, "demo_monitor_sector_bank").at("/runtime_warning").asText()).isEqualTo(SECTOR_WARNING);
        assertThat(ruleOf(list, "demo_monitor_vd_surge_all").has("runtime_warning")).isFalse();
        assertThat(ruleOf(list, "demo_monitor_market_limit_up").at("/runtime_warning").asText())
                .isEqualTo(MARKET_TRUTH_WARNING);

        // 幂等：重复 seed 不产生重复行（固定 demo id upsert），generated 恒为模板数
        JsonNode again = Api.call(port, alice, "POST", "/api/monitor-rules/seed", null);
        assertThat(again.at("/body/generated").asInt()).isEqualTo(SEED_COUNT);
        assertThat(idsOf(Api.call(port, alice, "GET", "/api/monitor-rules", null)).size()).isEqualTo(before + SEED_COUNT);
    }

    // ------------------------------------------------------------- 用户隔离

    @Test
    @Order(9)
    void perUserDataIsolation() throws Exception {
        // B 看不到 A 的规则
        assertThat(Api.call(port, bob, "GET", "/api/monitor-rules", null).at("/body/rules").size()).isZero();

        // B 删 A 的规则 → 400 MONITOR-010，A 的规则原封不动
        assertThat(Api.call(port, bob, "DELETE", "/api/monitor-rules/rule_rt_full", null)
                .at("/body/errCode").asText()).isEqualTo("MONITOR-010");
        assertThat(ruleOf(Api.call(port, alice, "GET", "/api/monitor-rules", null), "rule_rt_full")).isNotNull();

        // 同 id 跨用户互不冲突（(user_id, id) 主键）：B 建同 id 规则得自己的行
        JsonNode bobSame = post(bob, fatSignalRule("rule_rt_full"));
        assertThat(bobSame.get("status").asInt()).isEqualTo(200);
        assertThat(bobSame.at("/body/rule/name").asText()).isEqualTo("全字段往返");
        assertThat(idsOf(Api.call(port, bob, "GET", "/api/monitor-rules", null))).containsExactly("rule_rt_full");
        assertThat(idsOf(Api.call(port, alice, "GET", "/api/monitor-rules", null)).contains("rule_rt_full")).isTrue();

        // B seed → 自己的 9 条演示规则；A 计数不变
        int aliceCount = idsOf(Api.call(port, alice, "GET", "/api/monitor-rules", null)).size();
        assertThat(Api.call(port, bob, "POST", "/api/monitor-rules/seed", null).at("/body/generated").asInt())
                .isEqualTo(SEED_COUNT);
        assertThat(idsOf(Api.call(port, bob, "GET", "/api/monitor-rules", null)).size()).isEqualTo(1 + SEED_COUNT);
        assertThat(idsOf(Api.call(port, alice, "GET", "/api/monitor-rules", null)).size()).isEqualTo(aliceCount);
    }

    JsonNode post(HttpClient client, String ruleJson) throws Exception {
        return Api.call(port, client, "POST", "/api/monitor-rules", ruleJson);
    }

    // ------------------------------------------------------------- per-user 上限

    @Test
    @Order(10)
    void perUserRuleLimitEnforced() throws Exception {
        // carol 独立用户跑满上限（MAX_RULES=20）
        for (int i = 0; i < MAX_RULES; i++) {
            JsonNode created = post(carol, """
                    {"id":"rule_limit_%02d","name":"上限 %d","type":"price","scope":"symbols",
                     "symbols":["600519.SH"],
                     "conditions":[{"field":"close","op":">","value":%d}]}
                    """.formatted(i, i, i));
            assertThat(created.get("status").asInt()).isEqualTo(200);
        }
        // 第 21 条 → 400 MONITOR-009
        JsonNode over = post(carol, """
                {"name":"超限","type":"price","scope":"symbols","symbols":["600519.SH"],
                 "conditions":[{"field":"close","op":">","value":999}]}
                """);
        assertThat(over.get("status").asInt()).isEqualTo(400);
        assertThat(over.at("/body/errCode").asText()).isEqualTo("MONITOR-009");

        // upsert 更新不占额度：改既有规则仍 200
        assertThat(post(carol, """
                {"id":"rule_limit_00","name":"上限 0 改","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1}]}
                """).get("status").asInt()).isEqualTo(200);

        // seed 一次要新建 9 条 → 超出剩余容量整批拒绝（不产生部分写入）
        JsonNode seed = Api.call(port, carol, "POST", "/api/monitor-rules/seed", null);
        assertThat(seed.get("status").asInt()).isEqualTo(400);
        assertThat(seed.at("/body/errCode").asText()).isEqualTo("MONITOR-009");
        assertThat(idsOf(Api.call(port, carol, "GET", "/api/monitor-rules", null)).size()).isEqualTo(MAX_RULES);

        // 删一条腾出额度 → 建新规则恢复可用（但一次 seed 需 9 条，仍拒）
        assertThat(Api.call(port, carol, "DELETE", "/api/monitor-rules/rule_limit_05", null)
                .get("status").asInt()).isEqualTo(200);
        assertThat(post(carol, """
                {"name":"腾位后新规则","type":"price","scope":"symbols","symbols":["600519.SH"],
                 "conditions":[{"field":"close","op":">","value":5}]}
                """).get("status").asInt()).isEqualTo(200);
    }

    // ------------------------------------------ 校验矩阵扩展（审查收口，alice 面）

    @Test
    @Order(11)
    void validationMatrixExtensionAndServerFieldStripping() throws Exception {
        // abnormal 分支（此前零覆盖）：direction / window / threshold 边界 + 合规可存
        assertThat(post("""
                {"id":"v_abn_dir","name":"异动方向","type":"abnormal","scope":"all",
                 "direction":"entry","threshold_pct":50}""").get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_abn_win","name":"异动窗口","type":"abnormal","scope":"all",
                 "direction":"up","abnormal_window":"7d","threshold_pct":50}""").get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_abn_th","name":"异动阈值","type":"abnormal","scope":"all",
                 "direction":"up","abnormal_window":"any","threshold_pct":151}""").get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_abn_ok","name":"异动合规","type":"abnormal","scope":"all",
                 "direction":"up","abnormal_window":"any","threshold_pct":80}""").get("status").asInt()).isEqualTo(200);

        // sector momentum 的 window_minutes 非法（7 不在 1/3/5/10/15）
        assertThat(post("""
                {"id":"v_sec_win","name":"板块窗口","type":"sector","sector_kind":"industry",
                 "sector_targets":[{"key":"881101","kind":"industry","name":"银行"}],
                 "sector_trigger":"momentum","window_minutes":7,"direction":"up","threshold_pct":2}""")
                .get("status").asInt()).isEqualTo(400);

        // asset_type 组合约束（TSP 镜像）：index 限 signal/price+symbols；分组仅 stock
        assertThat(post("""
                {"id":"v_idx_ladder","name":"index ladder","type":"ladder","asset_type":"index",
                 "scope":"symbols","symbols":["000001.SH"],"metric":"sealed_vol","threshold":0,
                 "direction":"up"}""").get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_etf_group","name":"etf group","type":"price","asset_type":"etf",
                 "scope":"watchlist_group","group_id":"1",
                 "conditions":[{"field":"close","op":">","value":1}]}""").get("status").asInt()).isEqualTo(400);

        // 类型 fail-closed（曾静默放行的口）：score_min 字符串 / basic_filter 非对象 /
        // symbols 嵌套对象 / enabled 非布尔 / lead_days 小数
        assertThat(post("""
                {"id":"v_score_str","name":"评分字符串","type":"strategy","strategy_id":"trend_breakout",
                 "direction":"entry","score_min":"low"}""").get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_bf_str","name":"过滤器字符串","type":"volume_delta",
                 "basic_filter":"all"}""").get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_sym_obj","name":"嵌套标的","type":"price","scope":"symbols",
                 "symbols":[{"x":1}],
                 "conditions":[{"field":"close","op":">","value":1}]}""").get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_enabled_str","name":"启用字符串","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"enabled":"yes",
                 "conditions":[{"field":"close","op":">","value":1}]}""").get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_lead_frac","name":"提前小数","type":"date","scope":"symbols",
                 "symbols":["600519.SH"],"remind_date":"2026-10-01","lead_days":2.5}""")
                .get("status").asInt()).isEqualTo(400);

        // 文本/集合护栏：name 超长（>64）/ webhook_url 伪协议
        assertThat(post("{\"id\":\"v_name_long\",\"name\":\"" + "长".repeat(65)
                + "\",\"type\":\"market\",\"scope\":\"all\","
                + "\"conditions\":[{\"field\":\"close\",\"op\":\">\",\"value\":1}]}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(post("""
                {"id":"v_wh_bad","name":"伪协议","type":"price","scope":"symbols","symbols":["600519.SH"],
                 "webhook_url":"file:///etc/passwd",
                 "conditions":[{"field":"close","op":">","value":1}]}""").get("status").asInt()).isEqualTo(400);

        // 服务端字段剥离：客户端伪造 runtime_warning 不落库不回显（可评估规则无假告警）
        JsonNode withFake = post("""
                {"id":"v_strip","name":"剥离验证","type":"price","scope":"symbols","symbols":["600519.SH"],
                 "runtime_warning":"客户端伪造",
                 "conditions":[{"field":"close","op":">","value":1}]}""");
        assertThat(withFake.get("status").asInt()).isEqualTo(200);
        JsonNode stripped = withFake.at("/body/rule/runtime_warning");
        assertThat(stripped.isMissingNode() || stripped.isNull()).isTrue();
    }
}
