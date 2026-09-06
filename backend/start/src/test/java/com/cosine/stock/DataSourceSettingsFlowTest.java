package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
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
import org.springframework.jdbc.core.JdbcTemplate;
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
import java.time.LocalDate;
import java.time.ZoneId;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票18 S1：设置中心之数据源凭证 + 能力探测 + 用户路由 + 捐赠 + 全局管道边界。
 * 注册/登录（首用户 ADMIN）→ 数据源 CRUD schema fail-closed（DS-001/002）→ 凭证加密入
 * user_secrets(datasource:{id})、API 只回掩码、DATA_SOURCE_CHANGE + SECRET_WRITE 审计（AC1）→
 * probe 按 starter 档探测回写 capabilities（WireMock 假上游按档位返回，AC2）→
 * 用户路由偏好 set/effective（USER 覆盖 + GLOBAL 兜底并存，AC3）→ 捐赠入全局池
 * （池内加密 + donated 标记 + 管理员只读元数据，AC5/AC6）→
 * AC4 边界：用户密钥在侧、池 key 在侧，全局日K同步只带池 key 上游 —— 用户 key 零出现。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DataSourceSettingsFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    static final LocalDate DAY1 = LocalDate.of(2026, 9, 3);
    static final LocalDate DAY2 = LocalDate.of(2026, 9, 4);

    static final WireMockServer TICKFLOW = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
    static final WireMockServer FUYAO = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    static final Path DATA_DIR;

    static {
        // WireMock 必须先于 Spring 上下文启动 —— @DynamicPropertySource 的 baseUrl 供应器
        // 在上下文创建期间解析（早于实例 @BeforeAll）
        TICKFLOW.start();
        FUYAO.start();
        try {
            DATA_DIR = Files.createTempDirectory("datasource-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> DATA_DIR.toAbsolutePath().toString());
        registry.add("app.data.tickflow.base-url", TICKFLOW::baseUrl);
        registry.add("app.data.fuyao.base-url", FUYAO::baseUrl);
        registry.add("app.data.tickflow.tier", () -> "starter");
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
    JdbcTemplate jdbc;

    HttpClient bob;
    HttpClient carl;

    @BeforeAll
    void stubUpstreamsAndClients() throws Exception {
        // （WireMock 已在 static 块启动；此处只注册 stub 与登录用户）
        // ---- tickflow：probe（POST /v1/quotes 按 header 区分 key）----
        TICKFLOW.stubFor(post(urlPathEqualTo("/v1/quotes"))
                .withHeader("x-api-key", equalTo("tk-main-key"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":[{\"symbol\":\"600519.SH\",\"last_price\":10.0}]}")));
        TICKFLOW.stubFor(post(urlPathEqualTo("/v1/quotes"))
                .withHeader("x-api-key", equalTo("tk-bad-key"))
                .willReturn(aResponse().withStatus(403)
                        .withBody("{\"code\":40300,\"message\":\"invalid api key\"}")));

        // ---- tickflow：klines/batch（先注册无 header 的通用 stub，后注册 header 精确匹配覆盖）----
        // 无 key 请求（none 档 probe / free-api 通道）→ 单标的最小数据
        TICKFLOW.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":{\"600519.SH\":{\"timestamp\":[" + dayMs(DAY1) + "],"
                                + "\"open\":[10.0],\"high\":[10.1],\"low\":[9.9],\"close\":[10.0],"
                                + "\"volume\":[100.0],\"amount\":[1000.0]}}}")));
        // 全局管道（AC4）：池 key → 双标的日K（与 PipelineFlowTest 同形状）
        TICKFLOW.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .withHeader("x-api-key", equalTo("pool-key-bbb"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(twoSymbolKlines())));
        // 复权因子（adjustment 同步用）
        TICKFLOW.stubFor(get(urlPathEqualTo("/v1/klines/ex_factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":{}}")));

        // ---- fuyao：probe（全市场快照最小窗口）+ adjustment 同步空事件 ----
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/prices/snapshot"))
                .withQueryParam("limit", equalTo("1"))
                .withQueryParam("offset", equalTo("1"))
                .withHeader("X-api-key", equalTo("fy-key-1"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"message\":\"ok\",\"request_id\":\"r1\","
                                + "\"data\":{\"item\":[{\"thscode\":\"600519.SH\"}]}}")));
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/prices/snapshot"))
                .withQueryParam("limit", equalTo("1"))
                .withQueryParam("offset", equalTo("1"))
                .withHeader("X-api-key", equalTo("fy-bad"))
                .willReturn(aResponse().withStatus(401).withBody("unauthorized")));
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/corporate-actions/adjustment-factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"message\":\"ok\",\"request_id\":\"r1\","
                                + "\"data\":{\"thscode\":\"600519.SH\",\"item\":[]}}")));

        bob = client();
        carl = client();
        assertThat(call(bob, "POST", "/api/auth/register",
                "{\"username\":\"dsbob\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call(bob, "POST", "/api/auth/login",
                "{\"username\":\"dsbob\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call(carl, "POST", "/api/auth/register",
                "{\"username\":\"dscarl\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
        assertThat(call(carl, "POST", "/api/auth/login",
                "{\"username\":\"dscarl\",\"password\":\"secret123\"}").get("status").asInt()).isEqualTo(200);
    }

    private static long dayMs(LocalDate day) {
        return day.atStartOfDay(CN).toInstant().toEpochMilli();
    }

    private static String twoSymbolKlines() {
        long d1 = dayMs(DAY1);
        long d2 = dayMs(DAY2);
        return """
                {"code":0,"data":{
                  "600519.SH":{"timestamp":[%d,%d],
                    "open":[10.0,11.0],"high":[10.1,11.3],"low":[9.9,10.9],
                    "close":[10.0,11.2],"volume":[100.0,120.0],"amount":[1000.0,1300.0]},
                  "000001.SZ":{"timestamp":[%d,%d],
                    "open":[10.0,10.05],"high":[10.1,10.2],"low":[9.9,10.0],
                    "close":[10.0,10.1],"volume":[100.0,110.0],"amount":[1000.0,1100.0]}}}
                """.formatted(d1, d2, d1, d2);
    }

    HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    JsonNode call(HttpClient client, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" +
                (raw.body() == null || raw.body().isEmpty() ? "null" : raw.body()) + "}");
    }

    JsonNode call(String method, String path, String body) throws Exception {
        return call(bob, method, path, body);
    }

    JsonNode call(String method, String path) throws Exception {
        return call(bob, method, path, null);
    }

    long sourceIdByName(String name) {
        return jdbc.queryForObject(
                "SELECT id FROM user_data_sources WHERE name = ?", Long.class, name);
    }

    /** probe 响应里的 capabilities 是 JSONB 字符串形态 → 解析成对象断言。 */
    JsonNode capsJson(JsonNode probeResp) throws Exception {
        return JSON.readTree(probeResp.at("/body/data/capabilities").asText());
    }

    @Test
    @Order(1)
    void crudRejectsInvalidSchemaAndStoresSecretEncrypted() throws Exception {
        // 非法 provider（DS-001）
        JsonNode badProvider = call("POST", "/api/settings/datasources",
                "{\"name\":\"x\",\"provider\":\"wind\",\"tier\":\"standard\"}");
        assertThat(badProvider.get("status").asInt()).isEqualTo(400);
        assertThat(badProvider.at("/body/errCode").asText()).isEqualTo("DS-001");

        // tickflow 缺 tier（DS-002 fail-closed）
        JsonNode noTier = call("POST", "/api/settings/datasources",
                "{\"name\":\"x\",\"provider\":\"tickflow\"}");
        assertThat(noTier.get("status").asInt()).isEqualTo(400);
        assertThat(noTier.at("/body/errCode").asText()).isEqualTo("DS-002");

        // tickflow 未知档位（不臆造）
        JsonNode badTier = call("POST", "/api/settings/datasources",
                "{\"name\":\"x\",\"provider\":\"tickflow\",\"tier\":\"premium\"}");
        assertThat(badTier.get("status").asInt()).isEqualTo(400);
        assertThat(badTier.at("/body/errCode").asText()).isEqualTo("DS-002");

        // fuyao 显式他值档位拒绝
        JsonNode fuyaoTier = call("POST", "/api/settings/datasources",
                "{\"name\":\"x\",\"provider\":\"fuyao\",\"tier\":\"basic\"}");
        assertThat(fuyaoTier.get("status").asInt()).isEqualTo(400);
        assertThat(fuyaoTier.at("/body/errCode").asText()).isEqualTo("DS-002");

        // 合法创建：凭证加密入 user_secrets(datasource:{id})，API 只回掩码（AC1）
        JsonNode created = call("POST", "/api/settings/datasources", """
                {"name":"tf-main","provider":"tickflow","tier":"starter",
                 "apiKey":"tk-main-key","enabled":true}
                """);
        assertThat(created.get("status").asInt()).isEqualTo(200);
        long tfMainId = created.at("/body/data/id").asLong();
        assertThat(tfMainId).isPositive();
        assertThat(created.at("/body/data/hasSecret").asBoolean()).isTrue();
        assertThat(created.at("/body/data/maskedKey").asText()).contains("***");
        assertThat(created.toString()).doesNotContain("tk-main-key");

        // 库中密文（provider 约定 datasource:{id}）
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM user_secrets WHERE provider = ?",
                Integer.class, "datasource:" + tfMainId)).isEqualTo(1);
        byte[] ciphertext = jdbc.queryForObject(
                "SELECT ciphertext FROM user_secrets WHERE provider = ?",
                byte[].class, "datasource:" + tfMainId);
        assertThat(new String(ciphertext)).doesNotContain("tk-main-key");

        // 审计：DATA_SOURCE_CHANGE + SECRET_WRITE
        Integer changes = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE action = 'DATA_SOURCE_CHANGE'
                  AND user_id = (SELECT id FROM users WHERE username = 'dsbob')
                  AND detail ->> 'op' = 'create'
                """, Integer.class);
        assertThat(changes).isGreaterThanOrEqualTo(1);
        Integer secretWrites = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE action = 'SECRET_WRITE' AND detail ->> 'provider' = ?
                """, Integer.class, "datasource:" + tfMainId);
        assertThat(secretWrites).isEqualTo(1);

        // 同名拒绝（DS-004）
        JsonNode dup = call("POST", "/api/settings/datasources",
                "{\"name\":\"tf-main\",\"provider\":\"tickflow\",\"tier\":\"starter\"}");
        assertThat(dup.get("status").asInt()).isEqualTo(400);
        assertThat(dup.at("/body/errCode").asText()).isEqualTo("DS-004");

        // 列表无明文
        JsonNode list = call("GET", "/api/settings/datasources/list");
        assertThat(list.at("/body/data").toString()).doesNotContain("tk-main-key");
    }

    @Test
    @Order(2)
    void probeWritesCapabilitiesPerTierFromFakeUpstreams() throws Exception {
        // starter 档：POST /v1/quotes 成功 → tiers.yaml starter 能力集（AC2）
        long tfMainId = sourceIdByName("tf-main");
        JsonNode probed = call("POST", "/api/settings/datasources/" + tfMainId + "/probe", null);
        assertThat(probed.get("status").asInt()).isEqualTo(200);
        assertThat(probed.at("/body/data/valid").asBoolean()).isTrue();
        JsonNode capabilities = capsJson(probed);
        assertThat(capabilities.path("provider").asText()).isEqualTo("tickflow");
        assertThat(capabilities.path("tier").asText()).isEqualTo("starter");
        assertThat(capabilities.path("capabilities").toString())
                .contains("quote.batch", "kline.daily.batch", "adj_factor");

        // capabilities JSONB 已回写（PG jsonb 归一化文本带空格 → 解析后断言）+ DATA_SOURCE_PROBE 审计
        String stored = jdbc.queryForObject(
                "SELECT capabilities::text FROM user_data_sources WHERE id = ?", String.class, tfMainId);
        JsonNode storedCaps = JSON.readTree(stored);
        assertThat(storedCaps.path("valid").asBoolean()).isTrue();
        assertThat(storedCaps.path("capabilities").toString()).contains("adj_factor");
        Integer probes = jdbc.queryForObject("""
                SELECT count(*) FROM audit_logs
                WHERE action = 'DATA_SOURCE_PROBE' AND detail ->> 'dataSourceId' = ?
                """, Integer.class, String.valueOf(tfMainId));
        assertThat(probes).isGreaterThanOrEqualTo(1);

        // none 档：无 key 走历史日K（free-api 通道）→ 受限能力集，无 quote/adj_factor
        long freeId = call("POST", "/api/settings/datasources",
                "{\"name\":\"tf-free\",\"provider\":\"tickflow\",\"tier\":\"none\"}")
                .at("/body/data/id").asLong();
        JsonNode freeProbe = call("POST", "/api/settings/datasources/" + freeId + "/probe", null);
        assertThat(freeProbe.at("/body/data/valid").asBoolean()).isTrue();
        assertThat(capsJson(freeProbe).path("capabilities").toString())
                .contains("kline.daily.batch")
                .doesNotContain("quote.batch", "adj_factor");

        // 403 → valid:false + error（不抛 500）
        call("POST", "/api/settings/datasources",
                "{\"name\":\"tf-bad\",\"provider\":\"tickflow\",\"tier\":\"starter\",\"apiKey\":\"tk-bad-key\"}");
        long badId = sourceIdByName("tf-bad");
        JsonNode badProbe = call("POST", "/api/settings/datasources/" + badId + "/probe", null);
        assertThat(badProbe.get("status").asInt()).isEqualTo(200);
        assertThat(badProbe.at("/body/data/valid").asBoolean()).isFalse();
        assertThat(badProbe.at("/body/data/error").asText()).isNotBlank();

        // fuyao：全市场快照最小探测 → snapshot 能力
        JsonNode fy = call("POST", "/api/settings/datasources",
                "{\"name\":\"fy-main\",\"provider\":\"fuyao\",\"tier\":\"standard\",\"apiKey\":\"fy-key-1\"}");
        long fyId = fy.at("/body/data/id").asLong();
        assertThat(fy.at("/body/data/tier").asText()).isEqualTo("standard");   // fuyao 固定 standard
        JsonNode fyProbe = call("POST", "/api/settings/datasources/" + fyId + "/probe", null);
        assertThat(fyProbe.at("/body/data/valid").asBoolean()).isTrue();
        assertThat(capsJson(fyProbe).path("capabilities").toString())
                .contains("snapshot.all_market");

        // fuyao 401 → valid:false
        call("POST", "/api/settings/datasources",
                "{\"name\":\"fy-bad\",\"provider\":\"fuyao\",\"tier\":\"standard\",\"apiKey\":\"fy-bad\"}");
        JsonNode fyBadProbe = call("POST", "/api/settings/datasources/"
                + sourceIdByName("fy-bad") + "/probe", null);
        assertThat(fyBadProbe.at("/body/data/valid").asBoolean()).isFalse();

        // 越权：carl 探测 bob 的数据源 → DS-003
        JsonNode foreign = call(carl, "POST",
                "/api/settings/datasources/" + tfMainId + "/probe", null);
        assertThat(foreign.get("status").asInt()).isEqualTo(400);
        assertThat(foreign.at("/body/errCode").asText()).isEqualTo("DS-003");
    }

    @Test
    @Order(3)
    void userRoutingCoexistsWithGlobalMatrix() throws Exception {
        // 非法 dataset / provider（fail-closed）
        JsonNode badDataset = call("PUT", "/api/settings/datasources/routing",
                "{\"dataset\":\"NOPE\",\"provider\":\"FUYAO\"}");
        assertThat(badDataset.get("status").asInt()).isEqualTo(400);
        assertThat(badDataset.at("/body/errCode").asText()).isEqualTo("DS-002");
        JsonNode badProvider = call("PUT", "/api/settings/datasources/routing",
                "{\"dataset\":\"DAILY_KLINE\",\"provider\":\"WIND\"}");
        assertThat(badProvider.get("status").asInt()).isEqualTo(400);
        assertThat(badProvider.at("/body/errCode").asText()).isEqualTo("DS-002");

        // 设置偏好：DAILY_KLINE → FUYAO（覆盖全局矩阵的 TickFlow 主源）
        JsonNode set = call("PUT", "/api/settings/datasources/routing",
                "{\"dataset\":\"DAILY_KLINE\",\"provider\":\"FUYAO\",\"priority\":5}");
        assertThat(set.get("status").asInt()).isEqualTo(200);
        assertThat(set.at("/body/data/provider").asText()).isEqualTo("FUYAO");

        // 列表 + 落库往返
        JsonNode list = call("GET", "/api/settings/datasources/routing/list");
        assertThat(list.at("/body/data").get(0).get("dataset").asText()).isEqualTo("DAILY_KLINE");
        assertThat(jdbc.queryForObject("""
                SELECT provider FROM user_dataset_routing
                WHERE user_id = (SELECT id FROM users WHERE username = 'dsbob')
                  AND dataset = 'DAILY_KLINE'
                """, String.class)).isEqualTo("FUYAO");

        // 生效路由：USER 覆盖 + GLOBAL 兜底并存（AC3：与票11 矩阵不冲突）
        JsonNode effective = call("GET", "/api/settings/datasources/routing/effective");
        assertThat(effective.get("status").asInt()).isEqualTo(200);
        JsonNode routes = effective.at("/body/data");
        assertThat(routes.toString()).contains("DAILY_KLINE");
        boolean dailyKlineUser = false;
        boolean snapshotGlobalTickflow = false;
        for (JsonNode route : routes) {
            if ("DAILY_KLINE".equals(route.get("dataset").asText())) {
                dailyKlineUser = "FUYAO".equals(route.get("provider").asText())
                        && "USER".equals(route.get("source").asText());
            }
            if ("SNAPSHOT".equals(route.get("dataset").asText())) {
                snapshotGlobalTickflow = "TICKFLOW".equals(route.get("provider").asText())
                        && "GLOBAL".equals(route.get("source").asText());
            }
        }
        assertThat(dailyKlineUser).isTrue();
        assertThat(snapshotGlobalTickflow).isTrue();

        // 删除偏好 → 落回全局矩阵
        assertThat(call("DELETE", "/api/settings/datasources/routing/DAILY_KLINE", null)
                .get("status").asInt()).isEqualTo(200);
        JsonNode after = call("GET", "/api/settings/datasources/routing/effective");
        for (JsonNode route : after.at("/body/data")) {
            if ("DAILY_KLINE".equals(route.get("dataset").asText())) {
                assertThat(route.get("provider").asText()).isEqualTo("TICKFLOW");
                assertThat(route.get("source").asText()).isEqualTo("GLOBAL");
            }
        }
    }

    @Test
    @Order(4)
    void donateEncryptsIntoPoolAndAdminReadsMetadataOnly() throws Exception {
        long tfMainId = sourceIdByName("tf-main");

        // opt-in 捐赠（AC6）：登记贡献标记，池内加密
        JsonNode donated = call("POST", "/api/settings/datasources/" + tfMainId + "/donate", null);
        assertThat(donated.get("status").asInt()).isEqualTo(200);
        long poolId = donated.at("/body/data").asLong();
        assertThat(poolId).isPositive();

        long bobId = jdbc.queryForObject(
                "SELECT id FROM users WHERE username = 'dsbob'", Long.class);
        assertThat(jdbc.queryForObject(
                "SELECT donated FROM user_data_sources WHERE id = ?", Boolean.class, tfMainId)).isTrue();
        byte[] poolCipher = jdbc.queryForObject(
                "SELECT ciphertext FROM sys_data_source_pool WHERE id = ?", byte[].class, poolId);
        assertThat(new String(poolCipher)).doesNotContain("tk-main-key");
        assertThat(jdbc.queryForObject(
                "SELECT donated_by FROM sys_data_source_pool WHERE id = ?", Long.class, poolId))
                .isEqualTo(bobId);
        assertThat(jdbc.queryForObject(
                "SELECT label FROM sys_data_source_pool WHERE id = ?", String.class, poolId))
                .isEqualTo("tf-main");

        // 重复捐赠拒绝（DS-006）
        JsonNode again = call("POST", "/api/settings/datasources/" + tfMainId + "/donate", null);
        assertThat(again.get("status").asInt()).isEqualTo(400);
        assertThat(again.at("/body/errCode").asText()).isEqualTo("DS-006");

        // 无 key 数据源捐赠拒绝（DS-005）
        long freeId = sourceIdByName("tf-free");
        JsonNode noKey = call("POST", "/api/settings/datasources/" + freeId + "/donate", null);
        assertThat(noKey.get("status").asInt()).isEqualTo(400);
        assertThat(noKey.at("/body/errCode").asText()).isEqualTo("DS-005");

        // 管理员只读查询（AC5）：仅元数据，无密文列
        JsonNode pool = call("GET", "/api/admin/data-source/pool", null);
        assertThat(pool.get("status").asInt()).isEqualTo(200);
        String poolJson = pool.at("/body/data").toString();
        assertThat(poolJson).contains("tickflow").contains("tf-main");
        assertThat(poolJson).doesNotContain("ciphertext").doesNotContain("tk-main-key");

        // 非 ADMIN → 403
        JsonNode carlView = call(carl, "GET", "/api/admin/data-source/pool", null);
        assertThat(carlView.get("status").asInt()).isEqualTo(403);
        // 未登录 → 401
        assertThat(call(client(), "GET", "/api/admin/data-source/pool", null)
                .get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(5)
    void globalKlineSyncUsesPoolKeyAndNeverUserKey() throws Exception {
        // AC4 前置：用户密钥在侧（tickflow=user-key-aaa / fuyao 供复权同步）
        assertThat(call("PUT", "/api/settings/secrets/tickflow", "{\"value\":\"user-key-aaa\"}")
                .get("status").asInt()).isEqualTo(200);
        assertThat(call("PUT", "/api/settings/secrets/fuyao", "{\"value\":\"fy-key\"}")
                .get("status").asInt()).isEqualTo(200);

        // 池 key 在侧：再捐赠一个 tickflow 源（最新条目 = pool-key-bbb）
        call("POST", "/api/settings/datasources", """
                {"name":"tf-pool","provider":"tickflow","tier":"starter","apiKey":"pool-key-bbb"}
                """);
        JsonNode donated = call("POST", "/api/settings/datasources/"
                + sourceIdByName("tf-pool") + "/donate", null);
        assertThat(donated.get("status").asInt()).isEqualTo(200);

        // 复权同步（管道上下文）同样只认全局链：捐赠 fuyao 源供池
        call("POST", "/api/settings/datasources", """
                {"name":"fy-pool","provider":"fuyao","tier":"standard","apiKey":"fy-key"}
                """);
        assertThat(call("POST", "/api/settings/datasources/"
                + sourceIdByName("fy-pool") + "/donate", null).get("status").asInt()).isEqualTo(200);

        int klinesBefore = TICKFLOW.findAll(
                getRequestedFor(urlPathEqualTo("/v1/klines/batch"))).size();

        // 触发全局盘后管道（ADMIN 手动重跑）
        JsonNode rerun = call("POST", "/api/data/pipeline/post-market/rerun?forced=true", null);
        assertThat(rerun.get("status").asInt()).isEqualTo(200);
        assertThat(rerun.at("/body/data/status").asText()).isEqualTo("SUCCEEDED");

        // AC4：全局日K同步只带池 key 上游；用户 key 在全局 kline 路径零出现
        int withPoolKey = TICKFLOW.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch"))
                .withHeader("x-api-key", equalTo("pool-key-bbb"))).size();
        int withUserKey = TICKFLOW.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch"))
                .withHeader("x-api-key", equalTo("user-key-aaa"))).size();
        assertThat(withPoolKey).isGreaterThanOrEqualTo(1);
        assertThat(withUserKey).isZero();
        // klines 总请数 = 前置 + 池 key 请求（无其他 key 形态）
        int total = TICKFLOW.findAll(getRequestedFor(urlPathEqualTo("/v1/klines/batch"))).size();
        assertThat(total).isEqualTo(klinesBefore + withPoolKey);
    }
}
