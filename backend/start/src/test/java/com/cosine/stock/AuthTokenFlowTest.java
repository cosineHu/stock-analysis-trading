package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M10a 票01/票02 全链 FlowTest（§11.5）：min-version 免认证 → 注册登录（cookie 面）→
 * token/login（形状 + 错误面）→ Bearer 访问受保护端点 → refresh 轮换（旧 refresh
 * 重放 401 防重放）→ revoke 单设备（access 即刻失效）→ devices 清单（凭据不回显）→
 * 设备推送注册 upsert（重复覆盖单行）→ revoke 全部。HTTP 客户端双通道分离：cookie 面
 * 带 CookieManager，Bearer 面裸客户端（证明与 session 并存、零 cookie 依赖）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuthTokenFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();

    /** cookie 面（register/login 与后续 session 端点）。 */
    static final HttpClient COOKIE = HttpClient.newBuilder()
            .cookieHandler(new CookieManager()).connectTimeout(Duration.ofSeconds(10)).build();
    /** Bearer 面：无 cookie，纯 Authorization 头。 */
    static final HttpClient BEARER = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    String call(HttpClient client, String method, String path, String body, String bearer) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String responseBody = raw.body();
        boolean json = responseBody != null
                && (responseBody.trim().startsWith("{") || responseBody.trim().startsWith("["));
        return "{\"status\":" + raw.statusCode() + ",\"body\":"
                + (json ? responseBody : "null") + "}";
    }

    JsonNode call(String method, String path, String body, String bearer) throws Exception {
        return JSON.readTree(call(BEARER, method, path, body, bearer));
    }

    /** 票01：access 装配形态与 session 一致（principal=username + ROLE_*）。 */
    long eveUserId() {
        return jdbc.queryForObject("SELECT id FROM users WHERE username = 'eve'", Long.class);
    }

    @Test
    @Order(1)
    void minVersionFreeAccess() throws Exception {
        JsonNode resp = call("GET", "/api/app/min-version", null, null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/min_version").asText()).isEqualTo("0.0.0");
        assertThat(resp.at("/body/latest_version").asText()).isEqualTo("0.0.0");
    }

    @Test
    @Order(2)
    void registerAndSessionLogin() throws Exception {
        assertThat(call(COOKIE, "POST", "/api/auth/register",
                "{\"username\":\"eve\",\"password\":\"secret123\"}", null))
                .contains("\"status\":200");
        assertThat(call(COOKIE, "POST", "/api/auth/login",
                "{\"username\":\"eve\",\"password\":\"secret123\"}", null))
                .contains("\"status\":200");
    }

    @Test
    @Order(3)
    void tokenLoginErrorFace() throws Exception {
        // 错误密码：统一登录链 AUTH-004 → 401（不区分用户不存在/密码错）
        JsonNode badPassword = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"wrong-pass\",\"device_id\":\"phone-x\"}", null);
        assertThat(badPassword.get("status").asInt()).isEqualTo(401);
        assertThat(badPassword.at("/body/errCode").asText()).isEqualTo("AUTH-004");

        // 缺 device_id：fail-closed schema（AUTH-TOKEN-02 → 400）
        JsonNode noDevice = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\"}", null);
        assertThat(noDevice.get("status").asInt()).isEqualTo(400);
        assertThat(noDevice.at("/body/errCode").asText()).isEqualTo("AUTH-TOKEN-02");
    }

    @Test
    @Order(4)
    void tokenLoginIssuesPairPerDevice() throws Exception {
        JsonNode phone1 = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\",\"device_id\":\"phone-1\",\"device_name\":\"Pixel 测试机\"}",
                null);
        assertThat(phone1.get("status").asInt()).isEqualTo(200);
        assertThat(phone1.at("/body/access_token").asText()).isNotBlank();
        assertThat(phone1.at("/body/refresh_token").asText()).isNotBlank();
        assertThat(phone1.at("/body/token_type").asText()).isEqualTo("Bearer");
        assertThat(phone1.at("/body/expires_in").asInt()).isEqualTo(1800);
        assertThat(phone1.at("/body/device_id").asText()).isEqualTo("phone-1");
        // §9.4：密码不回显
        assertThat(phone1.toString()).doesNotContain("secret123");

        JsonNode phone2 = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\",\"device_id\":\"phone-2\"}", null);
        assertThat(phone2.get("status").asInt()).isEqualTo(200);

        // 一设备一行：两台设备两行 ACTIVE
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM auth_tokens WHERE user_id = ? AND status = 'ACTIVE'",
                Integer.class, eveUserId());
        assertThat(rows).isEqualTo(2);
    }

    @Test
    @Order(5)
    void bearerAccessesProtectedEndpointsAndDevicesShape() throws Exception {
        JsonNode login = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\",\"device_id\":\"phone-1\"}", null);
        String access = login.at("/body/access_token").asText();
        String refresh = login.at("/body/refresh_token").asText();

        // 无 Bearer → 401（探针用仍受保护的监控规则面——knowledge/entries 已公共化，
        // 用户体系 v2 后不再代表「受保护」）；有 Bearer → 200（双通道可达）
        assertThat(call("GET", "/api/monitor-rules", null, null).get("status").asInt())
                .isEqualTo(401);
        JsonNode entries = call("GET", "/api/knowledge/entries?limit=5", null, access);
        assertThat(entries.get("status").asInt()).isEqualTo(200);

        // principal=username 装配形态与 session 一致（/api/auth/me 可用）
        JsonNode me = call("GET", "/api/auth/me", null, access);
        assertThat(me.get("status").asInt()).isEqualTo(200);
        assertThat(me.at("/body/data/username").asText()).isEqualTo("eve");

        // 设备清单形状：凭据材料不回显（§9.4），last_seen 被 Bearer 请求触碰
        JsonNode devices = call("GET", "/api/auth/token/devices", null, access);
        assertThat(devices.get("status").asInt()).isEqualTo(200);
        assertThat(devices.get("body").isArray()).isTrue();
        assertThat(devices.get("body").size()).isEqualTo(2);
        JsonNode mine = devices.get("body").valueStream()
                .filter(d -> "phone-1".equals(d.at("/device_id").asText()))
                .findFirst().orElseThrow();
        assertThat(mine.at("/device_name").asText()).isEqualTo("Pixel 测试机");
        assertThat(mine.at("/status").asText()).isEqualTo("ACTIVE");
        assertThat(mine.at("/last_seen_at").isNull()).isFalse();
        assertThat(mine.at("/created_at").isNull()).isFalse();
        assertThat(devices.toString()).doesNotContain("refresh").doesNotContain("hash");

        // 登录覆盖语义：同设备重登录换新 hash，旧行不重复（仍 2 行）
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM auth_tokens WHERE user_id = ?", Integer.class, eveUserId());
        assertThat(rows).isEqualTo(2);
        assertThat(refresh).isNotBlank();
    }

    @Test
    @Order(6)
    void refreshRotatesAndRejectsReplay() throws Exception {
        JsonNode login = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\",\"device_id\":\"phone-1\"}", null);
        String refresh1 = login.at("/body/refresh_token").asText();

        // 轮换：新 pair（新 access + 新 refresh）
        JsonNode rotated = call("POST", "/api/auth/token/refresh",
                "{\"device_id\":\"phone-1\",\"refresh_token\":\"" + refresh1 + "\"}", null);
        assertThat(rotated.get("status").asInt()).isEqualTo(200);
        String access2 = rotated.at("/body/access_token").asText();
        String refresh2 = rotated.at("/body/refresh_token").asText();
        assertThat(access2).isNotBlank();
        // access 为确定性 JWT（同秒同 claims 签名同串），轮换凭证以随机 refresh 断言；
        assertThat(refresh2).isNotBlank().isNotEqualTo(refresh1);
        assertThat(rotated.at("/body/device_id").asText()).isEqualTo("phone-1");

        // 防重放：旧 refresh 再用必须 401（AUTH-TOKEN-04）
        JsonNode replay = call("POST", "/api/auth/token/refresh",
                "{\"device_id\":\"phone-1\",\"refresh_token\":\"" + refresh1 + "\"}", null);
        assertThat(replay.get("status").asInt()).isEqualTo(401);
        assertThat(replay.at("/body/errCode").asText()).isEqualTo("AUTH-TOKEN-04");

        // 坏 refresh（随机串）同面 401；设备不匹配（拿 phone-1 的 refresh 冒充 phone-2）同面 401
        JsonNode garbage = call("POST", "/api/auth/token/refresh",
                "{\"device_id\":\"phone-1\",\"refresh_token\":\"not-a-valid-refresh-token\"}", null);
        assertThat(garbage.get("status").asInt()).isEqualTo(401);
        assertThat(garbage.at("/body/errCode").asText()).isEqualTo("AUTH-TOKEN-04");
        JsonNode crossDevice = call("POST", "/api/auth/token/refresh",
                "{\"device_id\":\"phone-2\",\"refresh_token\":\"" + refresh2 + "\"}", null);
        assertThat(crossDevice.get("status").asInt()).isEqualTo(401);

        // 新 pair 可用：access 可达受保护端点 + refresh 可再轮换
        assertThat(call("GET", "/api/knowledge/entries?limit=5", null, access2).get("status").asInt())
                .isEqualTo(200);
        JsonNode again = call("POST", "/api/auth/token/refresh",
                "{\"device_id\":\"phone-1\",\"refresh_token\":\"" + refresh2 + "\"}", null);
        assertThat(again.get("status").asInt()).isEqualTo(200);

        // 缺 refresh_token 字段 → 400 schema
        JsonNode missing = call("POST", "/api/auth/token/refresh",
                "{\"device_id\":\"phone-1\"}", null);
        assertThat(missing.get("status").asInt()).isEqualTo(400);
        assertThat(missing.at("/body/errCode").asText()).isEqualTo("AUTH-TOKEN-02");
    }

    @Test
    @Order(7)
    void revokeSingleDeviceKillsAccessImmediately() throws Exception {
        JsonNode login1 = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\",\"device_id\":\"phone-1\"}", null);
        JsonNode login2 = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\",\"device_id\":\"phone-2\"}", null);
        String access1 = login1.at("/body/access_token").asText();
        String refresh1 = login1.at("/body/refresh_token").asText();
        String access2 = login2.at("/body/access_token").asText();
        assertThat(call("GET", "/api/knowledge/entries?limit=5", null, access1).get("status").asInt())
                .isEqualTo(200);

        // 以 phone-2 的 Bearer 吊销 phone-1（单设备）
        JsonNode revoke = call("POST", "/api/auth/token/revoke",
                "{\"device_id\":\"phone-1\"}", access2);
        assertThat(revoke.get("status").asInt()).isEqualTo(200);
        assertThat(revoke.at("/body/revoked").asInt()).isEqualTo(1);

        // 该设备 access 即刻失效 401（不等 30min 自然过期），refresh 同断
        // （探针用仍受保护的监控面——knowledge/entries 已公共化，见用户体系 v2）
        assertThat(call("GET", "/api/monitor-rules", null, access1).get("status").asInt())
                .isEqualTo(401);
        JsonNode refreshAfter = call("POST", "/api/auth/token/refresh",
                "{\"device_id\":\"phone-1\",\"refresh_token\":\"" + refresh1 + "\"}", null);
        assertThat(refreshAfter.get("status").asInt()).isEqualTo(401);
        assertThat(refreshAfter.at("/body/errCode").asText()).isEqualTo("AUTH-TOKEN-04");

        // 其他设备不受影响
        assertThat(call("GET", "/api/knowledge/entries?limit=5", null, access2).get("status").asInt())
                .isEqualTo(200);
    }

    @Test
    @Order(8)
    void deviceRegisterUpsertsSingleRow() throws Exception {
        JsonNode login = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\",\"device_id\":\"phone-2\"}", null);
        String access = login.at("/body/access_token").asText();
        long userId = eveUserId();

        // 无 token → 401
        assertThat(call("POST", "/api/devices/register",
                "{\"platform\":\"android\",\"channel\":\"jpush\",\"token\":\"reg-id-1\"}", null)
                .get("status").asInt()).isEqualTo(401);

        // 白名单校验（fail-closed 400）
        JsonNode badPlatform = call("POST", "/api/devices/register",
                "{\"platform\":\"windows\",\"channel\":\"jpush\",\"token\":\"reg-id-1\"}", access);
        assertThat(badPlatform.get("status").asInt()).isEqualTo(400);
        assertThat(badPlatform.at("/body/errCode").asText()).isEqualTo("NOTIFY-002");
        JsonNode badChannel = call("POST", "/api/devices/register",
                "{\"platform\":\"android\",\"channel\":\"fcm\",\"token\":\"reg-id-1\"}", access);
        assertThat(badChannel.get("status").asInt()).isEqualTo(400);

        // 合法注册 → 200 + 形状（registration id 不回显）
        JsonNode created = call("POST", "/api/devices/register",
                "{\"platform\":\"android\",\"channel\":\"jpush\",\"token\":\"reg-id-1\",\"app_version\":\"1.2.0\"}",
                access);
        assertThat(created.get("status").asInt()).isEqualTo(200);
        assertThat(created.at("/body/data/platform").asText()).isEqualTo("android");
        assertThat(created.at("/body/data/channel").asText()).isEqualTo("jpush");
        assertThat(created.at("/body/data/app_version").asText()).isEqualTo("1.2.0");
        assertThat(created.at("/body/data/status").asText()).isEqualTo("ACTIVE");
        assertThat(created.toString()).doesNotContain("reg-id-1");

        // 重复注册覆盖（同 user+platform+channel 单行，token/app_version 更新）
        JsonNode again = call("POST", "/api/devices/register",
                "{\"platform\":\"android\",\"channel\":\"jpush\",\"token\":\"reg-id-2\",\"app_version\":\"1.3.0\"}",
                access);
        assertThat(again.get("status").asInt()).isEqualTo(200);
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM device_tokens WHERE user_id = ? AND platform = 'android' "
                        + "AND channel = 'jpush'", Integer.class, userId);
        assertThat(rows).isEqualTo(1);
        String token = jdbc.queryForObject(
                "SELECT token FROM device_tokens WHERE user_id = ? AND platform = 'android' "
                        + "AND channel = 'jpush'", String.class, userId);
        assertThat(token).isEqualTo("reg-id-2");
        String version = jdbc.queryForObject(
                "SELECT app_version FROM device_tokens WHERE user_id = ? AND platform = 'android' "
                        + "AND channel = 'jpush'", String.class, userId);
        assertThat(version).isEqualTo("1.3.0");
    }

    @Test
    @Order(9)
    void revokeAllAndV31ValueSetWidening() throws Exception {
        JsonNode login = call("POST", "/api/auth/token/login",
                "{\"username\":\"eve\",\"password\":\"secret123\",\"device_id\":\"phone-2\"}", null);
        String access = login.at("/body/access_token").asText();

        // 全部吊销（空体）：仅翻未吊销行（phone-1 在 Order(7) 已 REVOKED）
        JsonNode revoke = call("POST", "/api/auth/token/revoke", "{}", access);
        assertThat(revoke.get("status").asInt()).isEqualTo(200);
        assertThat(revoke.at("/body/revoked").asInt()).isEqualTo(1);
        assertThat(call("GET", "/api/monitor-rules", null, access).get("status").asInt())
                .isEqualTo(401);
        Integer activeRows = jdbc.queryForObject(
                "SELECT count(*) FROM auth_tokens WHERE user_id = ? AND status = 'ACTIVE'",
                Integer.class, eveUserId());
        assertThat(activeRows).isZero();

        // V31 渠道值集宽化：android_vendor 进 report.subscribe.channels 合法值集
        Integer widened = jdbc.queryForObject(
                "SELECT count(*) FROM config_definitions WHERE config_key = 'report.subscribe.channels' "
                        + "AND validation_rule LIKE '%android_vendor%'", Integer.class);
        assertThat(widened).isEqualTo(1);
    }
}
