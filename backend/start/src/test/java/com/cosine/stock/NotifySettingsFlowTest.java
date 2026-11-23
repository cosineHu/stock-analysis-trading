package com.cosine.stock;

import com.cosine.stock.app.notify.executor.SystemEventBridge;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票17 S1：推送渠道 + 事件路由 + 测试消息全链路。
 * 注册/登录（首用户 ADMIN）→ 渠道 schema fail-closed（AC1）→ 飞书渠道（secret 加密入
 * user_secrets、config 只回 secret_ref，AC2）→ 路由 SYSTEM→[渠道]（含越权渠道拒绝）→
 * POST test 端点 → WireMock 收到飞书形状 payload（AC3）→ 质量告警经 SYSTEM 桥真实送达 +
 * throttle 窗口聚合（AC4/AC6）→ 免打扰窗口内 deferred 零投递（AC5）→ 多渠道扇出（AC4）→
 * 邮件渠道走可替换网关（AC3 MVP 日志网关）→ 删除清理密文 + 审计。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NotifySettingsFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final WireMockServer WEBHOOK_MOCK = new WireMockServer(0);
    static final ObjectMapper JSON = new ObjectMapper();
    static HttpClient bob;
    static HttpClient carl;
    static int portValue;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    SystemEventBridge bridge;

    @BeforeAll
    static void setUp() {
        WEBHOOK_MOCK.start();
        WEBHOOK_MOCK.stubFor(post(urlPathEqualTo("/hook/feishu"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0}")));
        WEBHOOK_MOCK.stubFor(post(urlPathEqualTo("/hook/generic"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"ok\":true}")));
        bob = HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10)).build();
        carl = HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    @AfterAll
    static void stopMock() {
        WEBHOOK_MOCK.stop();
    }

    @BeforeEach
    void capturePort() {
        portValue = port;
    }

    JsonNode call(String method, String path) throws Exception {
        return call(method, path, null);
    }

    JsonNode call(String method, String path, String body) throws Exception {
        return call(bob, method, path, body);
    }

    JsonNode call(HttpClient client, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + portValue + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + raw.body() + "}");
    }

    long insertAlert(String alert) {
        return jdbc.queryForObject("""
                INSERT INTO audit_logs (user_id, action, detail)
                VALUES (NULL, 'QUALITY_ALERT', ?) RETURNING id
                """, Long.class, "{\"alert\":\"" + alert + "\"}");
    }

    @Test
    @Order(1)
    void registerAndLogin() throws Exception {
        assertThat(call(bob, "POST", "/api/auth/register",
                "{\"username\":\"bob\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call(bob, "POST", "/api/auth/login",
                "{\"username\":\"bob\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call(carl, "POST", "/api/auth/register",
                "{\"username\":\"carl\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call(carl, "POST", "/api/auth/login",
                "{\"username\":\"carl\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void rejectsInvalidChannelTypesAndSchemas() throws Exception {
        // 非法渠道类型（AC1）
        JsonNode badType = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"x\",\"channel_type\":\"sms\",\"config\":{}}");
        assertThat(badType.get("status").asInt()).isEqualTo(400);
        assertThat(badType.at("/body/errCode").asText()).isEqualTo("NOTIFY-001");

        // feishu 缺 url（AC1 fail-closed）
        JsonNode noUrl = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"x\",\"channel_type\":\"feishu_webhook\",\"config\":{\"secret\":\"s\"}}");
        assertThat(noUrl.get("status").asInt()).isEqualTo(400);
        assertThat(noUrl.at("/body/errCode").asText()).isEqualTo("NOTIFY-002");

        // url 非 http(s)
        JsonNode badUrl = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"x\",\"channel_type\":\"wecom_webhook\",\"config\":{\"url\":\"ftp://qyapi\"}}");
        assertThat(badUrl.get("status").asInt()).isEqualTo(400);
        assertThat(badUrl.at("/body/errCode").asText()).isEqualTo("NOTIFY-002");

        // 未知字段 fail-closed（拼写错误直接拒）
        JsonNode unknownField = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"x\",\"channel_type\":\"wecom_webhook\",\"config\":{\"url\":\"https://qy/hook\",\"secrets\":\"typo\"}}");
        assertThat(unknownField.get("status").asInt()).isEqualTo(400);
        assertThat(unknownField.at("/body/errCode").asText()).isEqualTo("NOTIFY-002");

        // email 缺 smtp 必填字段
        JsonNode missingSmtp = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"x\",\"channel_type\":\"email\",\"config\":{\"smtp_host\":\"smtp.example.com\"}}");
        assertThat(missingSmtp.get("status").asInt()).isEqualTo(400);
        assertThat(missingSmtp.at("/body/errCode").asText()).isEqualTo("NOTIFY-002");

        // 错类型：smtp_port 非整数
        JsonNode badPort = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"x\",\"channel_type\":\"email\",\"config\":{\"smtp_host\":\"s\",\"smtp_port\":\"abc\",\"from\":\"a@b.c\",\"to\":\"d@e.f\"}}");
        assertThat(badPort.get("status").asInt()).isEqualTo(400);
        assertThat(badPort.at("/body/errCode").asText()).isEqualTo("NOTIFY-002");

        // 路由：非法事件类型
        JsonNode badEvent = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"NOPE\",\"channel_ids\":[1]}");
        assertThat(badEvent.get("status").asInt()).isEqualTo(400);
        assertThat(badEvent.at("/body/errCode").asText()).isEqualTo("NOTIFY-005");

        // 路由：空渠道集合 / 不存在的渠道
        JsonNode emptyChannels = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"SYSTEM\",\"channel_ids\":[]}");
        assertThat(emptyChannels.get("status").asInt()).isEqualTo(400);
        assertThat(emptyChannels.at("/body/errCode").asText()).isEqualTo("NOTIFY-006");

        JsonNode ghostChannel = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"SYSTEM\",\"channel_ids\":[99999]}");
        assertThat(ghostChannel.get("status").asInt()).isEqualTo(400);
        assertThat(ghostChannel.at("/body/errCode").asText()).isEqualTo("NOTIFY-006");

        // 路由：免打扰时段格式非法
        JsonNode badQuiet = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"SYSTEM\",\"channel_ids\":[1],\"quiet_start\":\"ab:cd\",\"quiet_end\":\"07:00\"}");
        assertThat(badQuiet.get("status").asInt()).isEqualTo(400);
        assertThat(badQuiet.at("/body/errCode").asText()).isEqualTo("NOTIFY-006");
    }

    @Test
    @Order(3)
    void createFeishuChannelStoresSecretEncryptedAndReturnsOnlyRef() throws Exception {
        JsonNode created = call("POST", "/api/settings/notify/channels", """
                {"name":"feishu-main","channel_type":"feishu_webhook",
                 "config":{"url":"%s/hook/feishu","secret":"feishu-sign-secret-1"},
                 "enabled":true}
                """.formatted(WEBHOOK_MOCK.baseUrl()));
        assertThat(created.get("status").asInt()).isEqualTo(200);
        long channelId = created.at("/body/data/id").asLong();
        assertThat(channelId).isPositive();
        assertThat(created.at("/body/data/channel_type").asText()).isEqualTo("feishu_webhook");
        assertThat(created.at("/body/data/has_secret").asBoolean()).isTrue();

        // config 只回 secret_ref + 非敏感字段，无明文（AC2）
        assertThat(created.at("/body/data/config").asText())
                .contains("secret_ref", "notify-channel:" + channelId, "/hook/feishu")
                .doesNotContain("feishu-sign-secret-1");

        // 库中密文（provider 约定 notify-channel:{id}，AC2）
        Integer secrets = jdbc.queryForObject(
                "SELECT count(*) FROM user_secrets WHERE provider = ? AND key_version = 1",
                Integer.class, "notify-channel:" + channelId);
        assertThat(secrets).isEqualTo(1);
        byte[] ciphertext = jdbc.queryForObject(
                "SELECT ciphertext FROM user_secrets WHERE provider = ?",
                byte[].class, "notify-channel:" + channelId);
        assertThat(new String(ciphertext)).doesNotContain("feishu-sign-secret-1");

        // 列表同样无明文
        JsonNode list = call("GET", "/api/settings/notify/channels/list");
        assertThat(list.at("/body/data").toString()).doesNotContain("feishu-sign-secret-1");
    }

    @Test
    @Order(4)
    void routeRejectsForeignChannelAndAcceptsOwned() throws Exception {
        long feishuId = jdbc.queryForObject(
                "SELECT id FROM notification_channels WHERE name = 'feishu-main'", Long.class);

        // carl 的渠道：bob 引用 → 越权拒绝（fail-closed）
        JsonNode carlChannel = call(carl, "POST", "/api/settings/notify/channels",
                "{\"name\":\"carl-hook\",\"channel_type\":\"generic_webhook\","
                        + "\"config\":{\"url\":\"" + WEBHOOK_MOCK.baseUrl() + "/hook/never\"}}");
        assertThat(carlChannel.get("status").asInt()).isEqualTo(200);
        long carlChannelId = carlChannel.at("/body/data/id").asLong();

        JsonNode foreign = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"SYSTEM\",\"channel_ids\":[" + carlChannelId + "]}");
        assertThat(foreign.get("status").asInt()).isEqualTo(400);
        assertThat(foreign.at("/body/errCode").asText()).isEqualTo("NOTIFY-006");

        // 合法路由：SYSTEM → [feishu]，throttle 60s（AC4/AC6 前置）
        JsonNode route = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"SYSTEM\",\"channel_ids\":[" + feishuId + "],\"throttle_sec\":60}");
        assertThat(route.get("status").asInt()).isEqualTo(200);
        assertThat(route.at("/body/data/event_type").asText()).isEqualTo("SYSTEM");
        assertThat(route.at("/body/data/channel_ids").get(0).asLong()).isEqualTo(feishuId);
        assertThat(route.at("/body/data/throttle_sec").asInt()).isEqualTo(60);

        JsonNode list = call("GET", "/api/settings/notify/routes/list");
        assertThat(list.at("/body/data").toString()).contains("SYSTEM");

        // BIGINT[] 落库往返
        Long[] stored = jdbc.queryForObject(
                "SELECT channel_ids FROM notification_routes WHERE user_id = "
                        + "(SELECT id FROM users WHERE username = 'bob') AND event_type = 'SYSTEM'",
                (rs, i) -> (Long[]) rs.getArray(1).getArray());
        assertThat(stored).containsExactly(feishuId);
    }

    @Test
    @Order(5)
    void testEndpointDeliversFeishuShapedPayloadToWireMock() throws Exception {
        long channelId = jdbc.queryForObject(
                "SELECT id FROM notification_channels WHERE name = 'feishu-main'", Long.class);

        JsonNode result = call("POST", "/api/settings/notify/channels/" + channelId + "/test", null);
        assertThat(result.get("status").asInt()).isEqualTo(200);
        assertThat(result.at("/body/data/ok").asBoolean()).isTrue();
        assertThat(result.at("/body/data/error").isNull()).isTrue();

        // 飞书 payload 形状（msg_type/content.text），签名 secret 存在 → 附带 timestamp+sign
        WEBHOOK_MOCK.verify(postRequestedFor(urlPathEqualTo("/hook/feishu"))
                .withRequestBody(matchingJsonPath("$.msg_type", equalTo("text")))
                .withRequestBody(matchingJsonPath("$.content.text", containing("测试消息")))
                .withRequestBody(matchingJsonPath("$.sign"))
                .withRequestBody(matchingJsonPath("$.timestamp")));
    }

    @Test
    @Order(6)
    void qualityAlertReachesRouteAndThrottleAggregatesRepeats() throws Exception {
        // AC6：票15 质量告警（QUALITY_ALERT）经 SYSTEM 桥 → 路由 → 真实送达
        insertAlert("missing_rate_bps_above_threshold");
        int dispatched = bridge.flushNewAlerts();
        assertThat(dispatched).isEqualTo(1);

        int hitsAfterFirst = WEBHOOK_MOCK.findAll(
                postRequestedFor(urlPathEqualTo("/hook/feishu"))).size();
        assertThat(hitsAfterFirst).isGreaterThanOrEqualTo(1);
        WEBHOOK_MOCK.verify(postRequestedFor(urlPathEqualTo("/hook/feishu"))
                .withRequestBody(matchingJsonPath("$.content.text", containing("missing_rate_bps_above_threshold"))));

        // AC4：throttle_sec=60 窗口内的重复事件被聚合（第二次 flush 不再外呼）
        insertAlert("missing_rate_bps_above_threshold_again");
        assertThat(bridge.flushNewAlerts()).isEqualTo(1);
        int hitsAfterSecond = WEBHOOK_MOCK.findAll(
                postRequestedFor(urlPathEqualTo("/hook/feishu"))).size();
        assertThat(hitsAfterSecond).isEqualTo(hitsAfterFirst);
    }

    @Test
    @Order(7)
    void quietHoursWindowDefersDispatch() throws Exception {
        long feishuId = jdbc.queryForObject(
                "SELECT id FROM notification_channels WHERE name = 'feishu-main'", Long.class);
        int hitsBefore = WEBHOOK_MOCK.findAll(postRequestedFor(urlPathEqualTo("/hook/feishu"))).size();

        // 免打扰窗口覆盖当前时刻（UTC 时钟；±10min 在任何边界都含 now，含跨午夜回绕）
        LocalTime now = LocalTime.now(ZoneOffset.UTC).withSecond(0).withNano(0);
        String start = now.minusMinutes(10).toString();
        String end = now.plusMinutes(10).toString();
        JsonNode quiet = call("PUT", "/api/settings/notify/routes", """
                {"event_type":"SYSTEM","channel_ids":[%d],"throttle_sec":60,
                 "quiet_start":"%s","quiet_end":"%s"}
                """.formatted(feishuId, start, end));
        assertThat(quiet.get("status").asInt()).isEqualTo(200);
        assertThat(quiet.at("/body/data/quiet_start").asText()).isEqualTo(start);

        insertAlert("during_quiet_hours");
        assertThat(bridge.flushNewAlerts()).isEqualTo(1);
        assertThat(WEBHOOK_MOCK.findAll(postRequestedFor(urlPathEqualTo("/hook/feishu"))).size())
                .isEqualTo(hitsBefore);   // AC5：免打扰窗口内零投递

        // 清免打扰 + throttle=0 → 下一条告警立即送达（顺带验证路由更新生效）
        JsonNode cleared = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"SYSTEM\",\"channel_ids\":[" + feishuId + "],\"throttle_sec\":0}");
        assertThat(cleared.get("status").asInt()).isEqualTo(200);
        insertAlert("after_quiet_cleared");
        assertThat(bridge.flushNewAlerts()).isEqualTo(1);
        assertThat(WEBHOOK_MOCK.findAll(postRequestedFor(urlPathEqualTo("/hook/feishu"))).size())
                .isEqualTo(hitsBefore + 1);
    }

    @Test
    @Order(8)
    void singleEventFansOutToMultipleChannels() throws Exception {
        long feishuId = jdbc.queryForObject(
                "SELECT id FROM notification_channels WHERE name = 'feishu-main'", Long.class);
        // 通用 webhook 渠道：自定义头 + 头密钥
        JsonNode generic = call("POST", "/api/settings/notify/channels", """
                {"name":"generic-ops","channel_type":"generic_webhook",
                 "config":{"url":"%s/hook/generic","header_name":"X-Notify-Token","secret":"tok321-xyz"}}
                """.formatted(WEBHOOK_MOCK.baseUrl()));
        assertThat(generic.get("status").asInt()).isEqualTo(200);
        long genericId = generic.at("/body/data/id").asLong();

        JsonNode route = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"SYSTEM\",\"channel_ids\":[" + feishuId + "," + genericId + "],\"throttle_sec\":0}");
        assertThat(route.get("status").asInt()).isEqualTo(200);
        assertThat(route.at("/body/data/channel_ids").toString())
                .contains(String.valueOf(feishuId), String.valueOf(genericId));

        int feishuBefore = WEBHOOK_MOCK.findAll(postRequestedFor(urlPathEqualTo("/hook/feishu"))).size();
        int genericBefore = WEBHOOK_MOCK.findAll(postRequestedFor(urlPathEqualTo("/hook/generic"))).size();

        insertAlert("fanout_probe");
        assertThat(bridge.flushNewAlerts()).isEqualTo(1);
        assertThat(WEBHOOK_MOCK.findAll(postRequestedFor(urlPathEqualTo("/hook/feishu"))).size())
                .isEqualTo(feishuBefore + 1);
        assertThat(WEBHOOK_MOCK.findAll(postRequestedFor(urlPathEqualTo("/hook/generic"))).size())
                .isEqualTo(genericBefore + 1);

        // 通用 webhook：原始 JSON body + 头密钥（secret 解密自 user_secrets，AC2/AC3）
        WEBHOOK_MOCK.verify(postRequestedFor(urlPathEqualTo("/hook/generic"))
                .withHeader("X-Notify-Token", equalTo("tok321-xyz"))
                .withRequestBody(matchingJsonPath("$.title"))
                .withRequestBody(matchingJsonPath("$.message", containing("fanout_probe")))
                .withRequestBody(matchingJsonPath("$.event_type", equalTo("SYSTEM"))));

        // 响应绝无明文密钥（AC2）
        assertThat(generic.toString()).doesNotContain("tok321-xyz");
    }

    @Test
    @Order(9)
    void emailChannelUsesReplaceableGatewayForTestMessage() throws Exception {
        JsonNode created = call("POST", "/api/settings/notify/channels", """
                {"name":"mail-ops","channel_type":"email",
                 "config":{"smtp_host":"smtp.example.com","smtp_port":"465",
                           "from":"bot@example.com","to":"ops@example.com","password":"mail-pass-9"},
                 "enabled":true}
                """);
        assertThat(created.get("status").asInt()).isEqualTo(200);
        long mailId = created.at("/body/data/id").asLong();
        assertThat(created.at("/body/data/config").asText()).doesNotContain("mail-pass-9");
        assertThat(created.at("/body/data/has_secret").asBoolean()).isTrue();

        // 可替换 Gateway（AC3）：MVP 日志网关返回 ok；单测面已用记录型假实现验证接缝
        JsonNode result = call("POST", "/api/settings/notify/channels/" + mailId + "/test", null);
        assertThat(result.get("status").asInt()).isEqualTo(200);
        assertThat(result.at("/body/data/ok").asBoolean()).isTrue();
    }

    @Test
    @Order(10)
    void deleteChannelCleansSecretAndAudits() throws Exception {
        JsonNode created = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"doomed\",\"channel_type\":\"wecom_webhook\","
                        + "\"config\":{\"url\":\"https://qyapi.weixin.qq.com/hook-doomed\"}}");
        long doomedId = created.at("/body/data/id").asLong();
        assertThat(call("DELETE", "/api/settings/notify/channels/" + doomedId).get("status").asInt())
                .isEqualTo(200);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM notification_channels WHERE id = ?", Integer.class, doomedId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM user_secrets WHERE provider LIKE 'notify-channel:%'",
                Integer.class)).isGreaterThanOrEqualTo(2);   // 其余渠道密文仍在

        // NOTIFY_CHANNEL_CHANGE create/delete 审计 + SECRET_WRITE（票09 体系）
        Integer changes = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE action = 'NOTIFY_CHANNEL_CHANGE'
                  AND user_id = (SELECT id FROM users WHERE username = 'bob')
                  AND detail ->> 'op' IN ('create', 'delete')
                """, Integer.class);
        assertThat(changes).isGreaterThanOrEqualTo(2);
        Integer secretWrites = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE action = 'SECRET_WRITE'
                  AND detail ->> 'provider' LIKE 'notify-channel:%'
                """, Integer.class);
        assertThat(secretWrites).isGreaterThanOrEqualTo(1);
    }

    // ── M111：路由删除面（此前只有 PUT/list，保存后无从撤销） ──

    @Test
    @Order(11)
    void deleteRouteRemovesItAndSecondDeleteIs404() throws Exception {
        long feishuId = jdbc.queryForObject(
                "SELECT id FROM notification_channels WHERE name = 'feishu-main'", Long.class);
        // 用一个测试 8 没碰过的事件类型，避免与既有 SYSTEM 路由互相干扰
        JsonNode created = call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"REPORT_READY\",\"channel_ids\":[" + feishuId + "],\"throttle_sec\":120}");
        assertThat(created.get("status").asInt()).isEqualTo(200);
        assertThat(call("GET", "/api/settings/notify/routes/list").at("/body/data").toString())
                .contains("REPORT_READY");

        assertThat(call("DELETE", "/api/settings/notify/routes/REPORT_READY").get("status").asInt())
                .isEqualTo(200);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notification_routes WHERE event_type = 'REPORT_READY'
                  AND user_id = (SELECT id FROM users WHERE username = 'bob')
                """, Integer.class)).isZero();
        assertThat(call("GET", "/api/settings/notify/routes/list").at("/body/data").toString())
                .doesNotContain("REPORT_READY");

        // 重复删 = 「没有这个资源」→ 404 NOTIFY-007（不是静默 200，也不是 400）
        JsonNode again = call("DELETE", "/api/settings/notify/routes/REPORT_READY");
        assertThat(again.get("status").asInt()).isEqualTo(404);
        assertThat(again.at("/body/errCode").asText()).isEqualTo("NOTIFY-007");

        // 拼错的 eventType 是参数错（400 NOTIFY-005），不能也当 404——否则前端会把
        // 「类型写错」误认为「已删过」
        JsonNode typo = call("DELETE", "/api/settings/notify/routes/NOPE");
        assertThat(typo.get("status").asInt()).isEqualTo(400);
        assertThat(typo.at("/body/errCode").asText()).isEqualTo("NOTIFY-005");

        // 审计留痕：op=delete + 被删时的 eventType/throttleSec
        Integer audited = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE action = 'NOTIFY_ROUTE_CHANGE'
                  AND user_id = (SELECT id FROM users WHERE username = 'bob')
                  AND detail ->> 'op' = 'delete'
                  AND detail ->> 'eventType' = 'REPORT_READY'
                  AND (detail ->> 'throttleSec')::int = 120
                """, Integer.class);
        assertThat(audited).isEqualTo(1);
    }

    @Test
    @Order(12)
    void deleteRouteIsIsolatedAcrossUsers() throws Exception {
        long carlChannelId = jdbc.queryForObject("""
                SELECT c.id FROM notification_channels c
                JOIN users u ON u.id = c.user_id WHERE u.username = 'carl' LIMIT 1
                """, Long.class);
        int carlRoutesBefore = jdbc.queryForObject("""
                SELECT count(*) FROM notification_routes
                WHERE user_id = (SELECT id FROM users WHERE username = 'carl')
                """, Integer.class);

        // bob 删 CARL 的同类事件：bob 自己名下没有 → 404，carl 的行一点不动
        JsonNode res = call("DELETE", "/api/settings/notify/routes/BACKTEST_DONE");
        assertThat(res.get("status").asInt()).isEqualTo(404);
        assertThat(carlRoutesBefore).isZero();   // 前提：carl 本来就没配（隔离断言不依赖他人数据）
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notification_routes
                WHERE event_type = 'BACKTEST_DONE'
                """, Integer.class)).isZero();
        assertThat(carlChannelId).isPositive();
    }

    @Test
    @Order(13)
    void deleteChannelCascadesRouteReferencesWithoutLeavingEmptyShells() throws Exception {
        long feishuId = jdbc.queryForObject(
                "SELECT id FROM notification_channels WHERE name = 'feishu-main'", Long.class);
        JsonNode extra = call("POST", "/api/settings/notify/channels",
                "{\"name\":\"cascade-doomed\",\"channel_type\":\"wecom_webhook\","
                        + "\"config\":{\"url\":\"https://qyapi.weixin.qq.com/hook-cascade\"}}");
        long doomedId = extra.at("/body/data/id").asLong();

        // ① 与 feishu 共存的 MONITOR_HIT 路由 → 摘掉 doomed，保留 feishu
        assertThat(call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"MONITOR_HIT\",\"channel_ids\":[" + feishuId + "," + doomedId + "],"
                        + "\"throttle_sec\":0}").get("status").asInt()).isEqualTo(200);
        // ② 只有 doomed 的 BACKTEST_DONE 路由 → 摘空后整行删除
        assertThat(call("PUT", "/api/settings/notify/routes",
                "{\"event_type\":\"BACKTEST_DONE\",\"channel_ids\":[" + doomedId + "],"
                        + "\"throttle_sec\":0}").get("status").asInt()).isEqualTo(200);

        assertThat(call("DELETE", "/api/settings/notify/channels/" + doomedId).get("status").asInt())
                .isEqualTo(200);

        Long[] kept = jdbc.queryForObject("""
                SELECT channel_ids FROM notification_routes
                WHERE event_type = 'MONITOR_HIT'
                  AND user_id = (SELECT id FROM users WHERE username = 'bob')
                """, (rs, i) -> (Long[]) rs.getArray(1).getArray());
        assertThat(kept).containsExactly(feishuId);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notification_routes
                WHERE event_type = 'BACKTEST_DONE'
                  AND user_id = (SELECT id FROM users WHERE username = 'bob')
                """, Integer.class)).isZero();
        // 关键：没有任何 channel_ids = [] 的空壳（那行永远发不出、且保存会被 NOTIFY-006 拒）
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notification_routes
                WHERE user_id = (SELECT id FROM users WHERE username = 'bob')
                  AND cardinality(channel_ids) = 0
                """, Integer.class)).isZero();
    }
}
