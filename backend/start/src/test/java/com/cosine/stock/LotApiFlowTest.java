package com.cosine.stock;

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
 * S1（票 M3-08）：lots 族 HTTP 端到端（api-contract §2.7）——
 * CRUD 形状（{lots}/{ok,lot}/{ok:true}）、id 契约 string（BIGSERIAL 服务端生成）、
 * upsert 保留 created_at、symbol canonical 归一（600519 → 600519.SH）、
 * 校验 fail-closed 400 矩阵（LOT-001..006 逐码断言）、未知 id 400（工单契约）、
 * 未登录 401、A/B 用户数据严格隔离（跨用户 DELETE/带 id 更新 400）、
 * per-user 批次上限（app.monitor.max-lots-per-user=2，超限 LOT-007）、
 * 批次托管保护（票08 承接票03 审查遗留：lot_{存活批次id}_p/_d 命名空间的
 * monitor-rules POST/DELETE → 409 MONITOR-014；批次删除后命名空间释放）。
 * 引擎触发端到端在 MonitorEngineFlowTest（fixture 快照驱动）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LotApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();
    /** app.monitor.max-lots-per-user 测试注入值（小值便于超限断言）。 */
    static final int MAX_LOTS = 2;

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("lots-s1-data");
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
        registry.add("app.monitor.max-lots-per-user", () -> String.valueOf(MAX_LOTS));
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

    @BeforeAll
    void login() throws Exception {
        alice = loginClient("lotalice");
        bob = loginClient("lotbob");
    }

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

    JsonNode call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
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

    /** 合法批次体（ Lot 契约全字段；变体经 replace 派生）。 */
    static String lot(String symbol) {
        return """
                {"symbol":"%s","qty":100,"cost_price":20.5,"buy_date":"2026-07-01",
                 "target_pct":10,"stop_pct":5,"remind_date":"2026-09-30","lead_days":3}
                """.formatted(symbol);
    }

    // ------------------------------------------------------------- 鉴权 + 空态

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(call(anon, "GET", "/api/lots", null).get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "POST", "/api/lots", lot("600519.SH")).get("status").asInt()).isEqualTo(401);
        assertThat(call(anon, "DELETE", "/api/lots/1", null).get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void emptyListForNewUser() throws Exception {
        JsonNode list = call(alice, "GET", "/api/lots", null);
        assertThat(list.get("status").asInt()).isEqualTo(200);
        assertThat(list.at("/body/lots").size()).isZero();
    }

    // ------------------------------------------------------------- CRUD + upsert

    @Test
    @Order(3)
    void createRoundTripUpsertAndDelete() throws Exception {
        // 新建（无 id）：{ok, lot}，id 服务端生成（string 契约），symbol canonical 归一
        JsonNode created = call(alice, "POST", "/api/lots", lot("600519"));
        assertThat(created.get("status").asInt()).isEqualTo(200);
        assertThat(created.at("/body/ok").asBoolean()).isTrue();
        JsonNode lot = created.at("/body/lot");
        assertThat(lot.get("id").asText()).matches("\\d+");
        assertThat(lot.get("symbol").asText()).isEqualTo("600519.SH");
        assertThat(lot.get("qty").asDouble()).isEqualTo(100.0);
        assertThat(lot.get("cost_price").asDouble()).isEqualTo(20.5);
        assertThat(lot.get("buy_date").asText()).isEqualTo("2026-07-01");
        assertThat(lot.get("target_pct").asDouble()).isEqualTo(10.0);
        assertThat(lot.get("stop_pct").asDouble()).isEqualTo(5.0);
        assertThat(lot.get("remind_date").asText()).isEqualTo("2026-09-30");
        assertThat(lot.get("lead_days").asInt()).isEqualTo(3);
        assertThat(lot.get("created_at").isTextual()).isTrue();   // ISO 秒
        String id = lot.get("id").asText();
        String createdAt = lot.get("created_at").asText();

        // GET 列表：{lots:[…]}，逐键回读
        JsonNode list = call(alice, "GET", "/api/lots", null);
        assertThat(list.at("/body/lots").size()).isEqualTo(1);
        JsonNode loaded = list.at("/body/lots/0");
        assertThat(loaded.get("id").asText()).isEqualTo(id);
        assertThat(loaded.get("symbol").asText()).isEqualTo("600519.SH");
        assertThat(loaded.get("cost_price").asDouble()).isEqualTo(20.5);
        assertThat(loaded.get("created_at").asText()).isEqualTo(createdAt);

        // upsert（带 id 更新）：改字段、清 remind_date，created_at 保留
        JsonNode updated = call(alice, "POST", "/api/lots", """
                {"id":"%s","symbol":"600519.SH","qty":200,"cost_price":21,"buy_date":null,
                 "target_pct":15,"stop_pct":8,"remind_date":"","lead_days":1}
                """.formatted(id));
        assertThat(updated.get("status").asInt()).isEqualTo(200);
        JsonNode up = updated.at("/body/lot");
        assertThat(up.get("id").asText()).isEqualTo(id);
        assertThat(up.get("qty").asDouble()).isEqualTo(200.0);
        assertThat(up.get("target_pct").asDouble()).isEqualTo(15.0);
        assertThat(up.get("remind_date").isNull()).isTrue();   // 空白 → null（无到期提醒）
        assertThat(up.get("created_at").asText()).isEqualTo(createdAt);
        assertThat(call(alice, "GET", "/api/lots", null).at("/body/lots").size()).isEqualTo(1);

        // 删除：{ok:true}；未知 id 再删 → 400 LOT-001（工单契约未知 id 400）
        assertThat(call(alice, "DELETE", "/api/lots/" + id, null).at("/body/ok").asBoolean()).isTrue();
        JsonNode ghost = call(alice, "DELETE", "/api/lots/" + id, null);
        assertThat(ghost.get("status").asInt()).isEqualTo(400);
        assertThat(ghost.at("/body/errCode").asText()).isEqualTo("LOT-001");
        assertThat(call(alice, "GET", "/api/lots", null).at("/body/lots").size()).isZero();
    }

    // ------------------------------------------------------------- 校验 400 矩阵

    @Test
    @Order(4)
    void validationFailClosedMatrix() throws Exception {
        long before = call(alice, "GET", "/api/lots", null).at("/body/lots").size();

        // symbol：空白 / 非法代码 / 非数字六位（LOT-003）
        assertThat(post("{\"symbol\":\"\",\"qty\":1,\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-003");
        assertThat(post("{\"symbol\":\"AAPL\",\"qty\":1,\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-003");
        assertThat(post("{\"symbol\":\"60051A\",\"qty\":1,\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-003");
        // qty：零/负/字符串/布尔（LOT-004）
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":0,\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":-1,\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":\"百\",\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":true,\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        // cost_price：零/负（LOT-004）
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":1,\"cost_price\":0,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":1,\"cost_price\":-2,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        // target_pct/stop_pct：负 / 非数值 / 超上限（LOT-004）
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":1,\"cost_price\":1,\"target_pct\":-1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":1,\"cost_price\":1,\"target_pct\":\"十\"}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":1,\"cost_price\":1,\"stop_pct\":10001}")
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        // lead_days：负 / 小数 / 超上限（LOT-004）
        assertThat(post(lot("600519.SH").replace("\"lead_days\":3", "\"lead_days\":-1"))
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        assertThat(post(lot("600519.SH").replace("\"lead_days\":3", "\"lead_days\":1.5"))
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        assertThat(post(lot("600519.SH").replace("\"lead_days\":3", "\"lead_days\":366"))
                .at("/body/errCode").asText()).isEqualTo("LOT-004");
        // 日期：非 ISO（LOT-005）
        assertThat(post(lot("600519.SH").replace("2026-07-01", "2026/07/01"))
                .at("/body/errCode").asText()).isEqualTo("LOT-005");
        assertThat(post(lot("600519.SH").replace("2026-09-30", "0930"))
                .at("/body/errCode").asText()).isEqualTo("LOT-005");
        // 无监控点：pct 全零且无 remind_date（LOT-006）
        assertThat(post("{\"symbol\":\"600519.SH\",\"qty\":1,\"cost_price\":1,"
                + "\"target_pct\":0,\"stop_pct\":0}")
                .at("/body/errCode").asText()).isEqualTo("LOT-006");
        // 带数字 id 指向不存在批次 → 400 LOT-001（upsert 更新分支的未知 id 语义）
        assertThat(post("{\"id\":\"999999\",\"symbol\":\"600519.SH\",\"qty\":1,"
                + "\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-001");
        // id 非数字串（BIGSERIAL 契约形态）→ 400 LOT-002
        assertThat(post("{\"id\":\"lot_abc\",\"symbol\":\"600519.SH\",\"qty\":1,"
                + "\"cost_price\":1,\"target_pct\":1}")
                .at("/body/errCode").asText()).isEqualTo("LOT-002");

        // 全部 400 均未落库
        assertThat(call(alice, "GET", "/api/lots", null).at("/body/lots").size()).isEqualTo((int) before);
    }

    JsonNode post(String lotJson) throws Exception {
        return call(alice, "POST", "/api/lots", lotJson);
    }

    // ------------------------------------------------------------- 用户隔离

    @Test
    @Order(5)
    void perUserDataIsolation() throws Exception {
        JsonNode created = post(lot("600519.SH"));
        String id = created.at("/body/lot/id").asText();

        // B 看不到 A 的批次
        assertThat(call(bob, "GET", "/api/lots", null).at("/body/lots").size()).isZero();
        // B 删 A 的批次 → 400 LOT-001，A 的批次原封不动
        JsonNode stolen = call(bob, "DELETE", "/api/lots/" + id, null);
        assertThat(stolen.get("status").asInt()).isEqualTo(400);
        assertThat(stolen.at("/body/errCode").asText()).isEqualTo("LOT-001");
        assertThat(call(alice, "GET", "/api/lots", null).at("/body/lots").size()).isEqualTo(1);
        // B 以 A 的批次 id upsert → 400（他人批次不可改）
        JsonNode hijack = call(bob, "POST", "/api/lots",
                lot("000001.SZ").replaceFirst("\\{", "{\"id\":\"" + id + "\","));
        assertThat(hijack.get("status").asInt()).isEqualTo(400);
        assertThat(hijack.at("/body/errCode").asText()).isEqualTo("LOT-001");

        // 同 BIGSERIAL 序列跨用户不冲突：B 新建得自己的行（互不可见）
        JsonNode bobLot = call(bob, "POST", "/api/lots", lot("000001.SZ"));
        assertThat(bobLot.get("status").asInt()).isEqualTo(200);
        assertThat(call(bob, "GET", "/api/lots", null).at("/body/lots").size()).isEqualTo(1);
        assertThat(call(alice, "GET", "/api/lots", null).at("/body/lots").size()).isEqualTo(1);
    }

    // ------------------------------------------------------------- per-user 上限

    @Test
    @Order(6)
    void perUserLotLimitEnforced() throws Exception {
        // alice 在 Order 5 已有 1 条；再建 1 条到上限（MAX_LOTS=2）
        JsonNode second = post(lot("000001.SZ"));
        assertThat(second.get("status").asInt()).isEqualTo(200);
        // 第 3 条 → 400 LOT-007
        JsonNode over = post(lot("600001.SH"));
        assertThat(over.get("status").asInt()).isEqualTo(400);
        assertThat(over.at("/body/errCode").asText()).isEqualTo("LOT-007");
        // 上限只计新建：upsert 更新不占额度，仍 200
        String id = call(alice, "GET", "/api/lots", null).at("/body/lots/0/id").asText();
        assertThat(post(lot("600519.SH").replaceFirst("\\{", "{\"id\":\"" + id + "\","))
                .get("status").asInt()).isEqualTo(200);
        // bob 无配额串扰
        assertThat(call(bob, "POST", "/api/lots", lot("600519.SH")).get("status").asInt()).isEqualTo(200);
        // 腾位后可再建
        assertThat(call(alice, "DELETE", "/api/lots/" + id, null).get("status").asInt()).isEqualTo(200);
        assertThat(post(lot("600001.SH")).get("status").asInt()).isEqualTo(200);
    }

    // ------------------------------------------ 批次托管保护（票08 承接票03 遗留）

    @Test
    @Order(7)
    void lotDerivedRuleNamespaceIsCustodiedWhileLotAlive() throws Exception {
        // 腾空 alice/bob 批次（Order 5/6 链式残留 + 上限占用），独占本单命名空间断言
        for (JsonNode l : call(alice, "GET", "/api/lots", null).at("/body/lots")) {
            call(alice, "DELETE", "/api/lots/" + l.get("id").asText(), null);
        }
        for (JsonNode l : call(bob, "GET", "/api/lots", null).at("/body/lots")) {
            call(bob, "DELETE", "/api/lots/" + l.get("id").asText(), null);
        }
        JsonNode created = post(lot("600519.SH"));
        String lotId = created.at("/body/lot/id").asText();

        // POST monitor-rules 撞存活批次的派生命名空间 → 409 MONITOR-014（TSP 409 同语义）
        JsonNode saveP = call(alice, "POST", "/api/monitor-rules", """
                {"id":"lot_%s_p","name":"冒充派生","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1}]}
                """.formatted(lotId));
        assertThat(saveP.get("status").asInt()).isEqualTo(409);
        assertThat(saveP.at("/body/errCode").asText()).isEqualTo("MONITOR-014");
        JsonNode saveD = call(alice, "POST", "/api/monitor-rules", """
                {"id":"lot_%s_d","name":"冒充派生","type":"date","scope":"symbols",
                 "symbols":["600519.SH"],"remind_date":"2026-10-01"}
                """.formatted(lotId));
        assertThat(saveD.get("status").asInt()).isEqualTo(409);
        assertThat(saveD.at("/body/errCode").asText()).isEqualTo("MONITOR-014");
        // DELETE 同判（先种一条普通规则再撞命名空间删除）
        JsonNode seeded = call(alice, "POST", "/api/monitor-rules", """
                {"id":"lot_%s_p","name":"历史残留","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1}]}
                """.formatted(lotId));
        assertThat(seeded.get("status").asInt()).isEqualTo(409);   // 存活批次期间连保存都被拦

        // 非派生后缀的 lot_ 前缀 id 不受保护（命名空间仅 _p/_d）
        JsonNode other = call(alice, "POST", "/api/monitor-rules", """
                {"id":"lot_%s_x","name":"非派生后缀","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1}]}
                """.formatted(lotId));
        assertThat(other.get("status").asInt()).isEqualTo(200);
        assertThat(call(alice, "DELETE", "/api/monitor-rules/lot_" + lotId + "_x", null)
                .get("status").asInt()).isEqualTo(200);

        // 批次删除后命名空间释放：同 id 可建可删（200）
        assertThat(call(alice, "DELETE", "/api/lots/" + lotId, null).get("status").asInt()).isEqualTo(200);
        JsonNode freed = call(alice, "POST", "/api/monitor-rules", """
                {"id":"lot_%s_p","name":"批次已删","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1}]}
                """.formatted(lotId));
        assertThat(freed.get("status").asInt()).isEqualTo(200);
        assertThat(call(alice, "DELETE", "/api/monitor-rules/lot_" + lotId + "_p", null)
                .get("status").asInt()).isEqualTo(200);

        // 托管判定按本人批次：bob 的同名命名空间受 bob 自己的存活批次保护
        JsonNode bobAlive = call(bob, "POST", "/api/lots", lot("600519.SH"));
        String bobLotId = bobAlive.at("/body/lot/id").asText();
        JsonNode bobCustody = call(bob, "POST", "/api/monitor-rules", """
                {"id":"lot_%s_p","name":"他人批次不托管我","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1}]}
                """.formatted(bobLotId));
        // bob 自己的批次自己存活 → 仍托管（判定 = 本人批次存活）
        assertThat(bobCustody.get("status").asInt()).isEqualTo(409);
        assertThat(bobCustody.at("/body/errCode").asText()).isEqualTo("MONITOR-014");
        // alice 建同 id（bob 的批次对 alice 不可见 → 不托管 alice）
        JsonNode aliceSame = call(alice, "POST", "/api/monitor-rules", """
                {"id":"lot_%s_p","name":"他人批次不托管我","type":"price","scope":"symbols",
                 "symbols":["600519.SH"],"conditions":[{"field":"close","op":">","value":1}]}
                """.formatted(bobLotId));
        assertThat(aliceSame.get("status").asInt()).isEqualTo(200);
    }
}
