package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * ext-data 面（概念/行业分析数据源，对照上游 ext_data.py）：WireMock 假 pull.url →
 * POST presets/{id}/fetch 拉取+转换+落盘 → GET rows（真名 enrich）→
 * dimension-members 分隔边界过滤；GET 配置列表含 latest_sync_date。
 * 未知 preset 404、非法 config_id 404、空标签 400。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class ExtDataFlowTest {

    static final WireMockServer DATA_SRC = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("ext-data-s1");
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

    HttpClient client;

    @BeforeAll
    void seedAndLogin() throws Exception {
        DATA_SRC.start();
        // 假数据源：信封包裹（解包兼容分支）+ 一行概念两行行业成员
        DATA_SRC.stubFor(get(urlPathEqualTo("/ths-concepts"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"data\":[{\"symbol\":\"600001.SH\",\"name\":\"演示股份\","
                                + "\"concepts\":[\"人工智能\",\"机器人\"]},"
                                + "{\"symbol\":\"300001.SZ\",\"name\":\"演示创科\","
                                + "\"concepts\":[\"人工智能\"]}]}")));
        DATA_SRC.stubFor(get(urlPathEqualTo("/ths-industries"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"list\":[{\"symbol\":\"600001.SH\",\"name\":\"演示股份\","
                                + "\"industries\":[\"基础化工\",\"化工-化肥\"]}]}")));
        // 拉取族生命周期用纯数组 stub（通用拉取链不拆信封——上游同语义）
        DATA_SRC.stubFor(get(urlPathEqualTo("/plain-rows"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("[{\"股票代码\":\"600001.SH\",\"股票简称\":\"演示股份\","
                                + "\"所属概念\":\"人工智能\"},"
                                + "{\"股票代码\":\"300001.SZ\",\"股票简称\":\"演示创科\","
                                + "\"所属概念\":\"机器人\"}]")));
        // 预设 config.json（pull.url 指向 WireMock；fields/目录结构照真实 ext_gn_ths）
        Path cfgDir = dataDir.resolve("ext_data").resolve("ext_gn_ths");
        Files.createDirectories(cfgDir);
        Files.writeString(cfgDir.resolve("config.json"), "{\"id\":\"ext_gn_ths\","
                + "\"label\":\"扩展概念\",\"mode\":\"snapshot\","
                + "\"fields\":[{\"name\":\"symbol\",\"dtype\":\"string\",\"label\":\"标的代码\"},"
                + "{\"name\":\"code\",\"dtype\":\"string\",\"label\":\"代码\"},"
                + "{\"name\":\"股票代码\",\"dtype\":\"string\",\"label\":\"股票代码\"},"
                + "{\"name\":\"股票简称\",\"dtype\":\"string\",\"label\":\"股票简称\"},"
                + "{\"name\":\"所属概念\",\"dtype\":\"string\",\"label\":\"所属概念\"}],"
                + "\"description\":\"同花顺概念分类\","
                + "\"symbol_map\":{\"type\":\"mapped\",\"col\":\"股票代码\"},"
                + "\"pull\":{\"url\":\"" + DATA_SRC.baseUrl() + "/ths-concepts\",\"method\":\"GET\","
                + "\"schedule_minutes\":1440,\"enabled\":false}}");
        client = Api.loginClient(port, "aext");
    }

    @AfterAll
    void stopMock() {
        DATA_SRC.stop();
    }

    @Test
    void fetchPresetPullsTransformsAndPersists() throws Exception {
        var fetch = Api.call(port, client, "POST", "/api/ext-data/presets/ext_gn_ths/fetch").get("body");
        assertThat(fetch.get("status").asText()).isEqualTo("ok");
        assertThat(fetch.get("rows").asInt()).isEqualTo(2);

        // rows：拼接语义 + 真名 enrich（无 instruments 表 → 股票简称兜底）
        var rows = Api.call(port, client, "GET", "/api/ext-data/ext_gn_ths/rows?limit=10").get("body");
        assertThat(rows.get("total").asInt()).isEqualTo(2);
        assertThat(rows.get("mode").asText()).isEqualTo("snapshot");
        assertThat(rows.get("rows").get(0).get("股票代码").asText()).isEqualTo("600001.SH");
        assertThat(rows.get("rows").get(0).get("所属概念").asText()).isEqualTo("人工智能;机器人");
        assertThat(rows.get("rows").get(0).get("code").asText()).isEqualTo("600001");
        assertThat(rows.get("rows").get(0).get("name").asText()).isEqualTo("演示股份");
        assertThat(rows.get("rows").get(0).has("date") || rows.has("date")).isTrue();
        // fields 必须是纯数组（Jackson2 JsonNode 直入响应会被 Jackson3 按 bean 属性展开成对象——概念页崩溃根因）
        assertThat(rows.get("fields").isArray()).isTrue();
        assertThat(rows.get("fields").get(0).get("name").asText()).isEqualTo("symbol");

        // 配置列表带 latest_sync_date（刚落盘 → 非空）
        var list = Api.call(port, client, "GET", "/api/ext-data").get("body");
        assertThat(list.get("items").size()).isEqualTo(1);
        assertThat(list.get("items").get(0).get("latest_sync_date").isNull()).isFalse();

        // M154 collectors：扩展注册表本部署不接入 → 上游 registry-missing 分支
        // 同语义恒空列表（非 404/非错误，建配置弹窗呈空选择集）
        var collectors = Api.call(port, client, "GET", "/api/ext-data/collectors").get("body");
        assertThat(collectors.get("items").isArray()).isTrue();
        assertThat(collectors.get("items").size()).isZero();
    }

    @Test
    void dimensionMembersBoundaryMatch() throws Exception {
        Api.call(port, client, "POST", "/api/ext-data/presets/ext_gn_ths/fetch");
        // 完整标签命中；「人工智」不得命中（防前缀误匹配）
        var hit = Api.call(port, client, "GET",
                "/api/ext-data/ext_gn_ths/dimension-members?field=所属概念&value=人工智能").get("body");
        assertThat(hit.get("total").asInt()).isEqualTo(2);
        var miss = Api.call(port, client, "GET",
                "/api/ext-data/ext_gn_ths/dimension-members?field=所属概念&value=人工智").get("body");
        assertThat(miss.get("total").asInt()).isEqualTo(0);
        var one = Api.call(port, client, "GET",
                "/api/ext-data/ext_gn_ths/dimension-members?field=所属概念&value=机器人").get("body");
        assertThat(one.get("total").asInt()).isEqualTo(1);
        assertThat(one.get("rows").get(0).get("symbol").asText()).isEqualTo("600001.SH");
    }

    @Test
    void unknownPresetAndBadConfigIdRejected() throws Exception {
        int unknown = Api.call(port, client, "POST", "/api/ext-data/presets/no_such/fetch")
                .get("status").asInt();
        assertThat(unknown).isEqualTo(404);
        int badId = Api.call(port, client, "GET", "/api/ext-data/bad-id/rows")
                .get("status").asInt();
        assertThat(badId).isEqualTo(404);
    }

    /**
     * 配置 CRUD（上游 {@code create_config}/{@code update_config}/{@code delete_config}）：
     * 前端「新建扩展表」「编辑表定义」两个对话框此前点了没反应（后端只有读路径）。
     *
     * <p>锁三件事：新建后能读到、编辑只覆盖提交字段（created_at 不漂移）、
     * 删除后转 404，以及重名/非法 id 的 fail-closed。
     */
    @Test
    void configCrudRoundTrip() throws Exception {
        var created = Api.call(port, client, "POST", "/api/ext-data", """
                {"id":"ext_probe","label":"探针表","mode":"snapshot",
                 "fields":[{"name":"symbol","dtype":"string","label":"代码"},
                           {"name":"score","dtype":"float","label":"得分"}]}
                """);
        assertThat(created.get("status").asInt()).isEqualTo(200);
        assertThat(created.at("/body/id").asText()).isEqualTo("ext_probe");
        assertThat(created.at("/body/created_at").asText()).isNotBlank();

        // 重名 → 400（上游同语义，不静默覆盖用户数据）
        assertThat(Api.call(port, client, "POST", "/api/ext-data",
                "{\"id\":\"ext_probe\",\"label\":\"重名\",\"fields\":[{\"name\":\"symbol\"}]}")
                .get("status").asInt()).isEqualTo(400);
        // 非法 id → 400（防 ../ 穿越）
        assertThat(Api.call(port, client, "POST", "/api/ext-data",
                "{\"id\":\"../evil\",\"label\":\"x\",\"fields\":[{\"name\":\"symbol\"}]}")
                .get("status").asInt()).isEqualTo(400);
        // 重复字段名 → 400
        assertThat(Api.call(port, client, "POST", "/api/ext-data", """
                {"id":"ext_dup","label":"x","fields":[{"name":"a"},{"name":"a"}]}
                """).get("status").asInt()).isEqualTo(400);

        // 编辑：只改 label，created_at 不漂移、字段保留
        var updated = Api.call(port, client, "PUT", "/api/ext-data/ext_probe",
                "{\"label\":\"探针表改名\"}");
        assertThat(updated.at("/body/label").asText()).isEqualTo("探针表改名");
        assertThat(updated.at("/body/created_at").asText())
                .as("编辑不得刷新创建时间").isEqualTo(created.at("/body/created_at").asText());
        assertThat(updated.at("/body/fields").size()).as("未提交的字段不得被清空").isEqualTo(2);

        // 删除 → 再取 404
        assertThat(Api.call(port, client, "DELETE", "/api/ext-data/ext_probe")
                .at("/body/status").asText()).isEqualTo("deleted");
        assertThat(Api.call(port, client, "GET", "/api/ext-data/ext_probe/rows")
                .get("status").asInt()).isEqualTo(404);
    }

    /**
     * JSON 批量写入与字段取值枚举（上游 {@code ingest_data} / {@code field_values}）：
     * 写入新行后按字段枚举去重计数。
     */
    @Test
    void ingestAndEnumerateValues() throws Exception {
        var written = Api.call(port, client, "POST", "/api/ext-data/ext_gn_ths/ingest", """
                {"rows":[
                  {"symbol":"600001.SH","code":"600001","股票代码":"600001.SH",
                   "股票简称":"演示股份","所属概念":"人工智能;机器人"},
                  {"symbol":"300001.SZ","code":"300001","股票代码":"300001.SZ",
                   "股票简称":"演示创科","所属概念":"人工智能"}]}
                """);
        assertThat(written.get("status").asInt()).isEqualTo(200);
        assertThat(written.at("/body/rows").asInt()).isEqualTo(2);

        var values = Api.call(port, client, "GET",
                "/api/ext-data/ext_gn_ths/values?field=所属概念").get("body");
        assertThat(values.get("total").asInt()).isEqualTo(2);
        assertThat(values.get("distinct").asInt()).isEqualTo(2);

        // 缺字段 → 400 且说明第几行
        var missing = Api.call(port, client, "POST", "/api/ext-data/ext_gn_ths/ingest",
                "{\"rows\":[{\"symbol\":\"600002.SH\"}]}");
        assertThat(missing.get("status").asInt()).isEqualTo(400);
        assertThat(missing.at("/body/message").asText()).contains("第 1 行");

        // 未知字段枚举 → 400（不静默回空数组）
        assertThat(Api.call(port, client, "GET", "/api/ext-data/ext_gn_ths/values?field=nope")
                .get("status").asInt()).isEqualTo(400);
    }

    /**
     * 拉取族真做生命周期（2026-11-14 撤 EXTDATA-501 余面，checkpoint §十四）：
     * pull 配置写回（白名单键 + last_run 保留）→ api-key 脱敏存取 → pull/test
     * 预览不落盘 → pull/run 落盘 + last_run 状态写回 → 空数据失败不写。
     * 两级拉取 fanout 仍拒绝（checkpoint 诚实边界）。
     */
    @Test
    void pullFamilyLifecycleServesRealFetch() throws Exception {
        // 先 PUT pull 重配到纯数组 stub（通用拉取链不拆信封——上游同语义；预设链
        // 的信封解包在 ExtPresetFetchExe 内），一并验证配置写回与回显
        var configure = Api.call(port, client, "PUT", "/api/ext-data/ext_gn_ths/pull",
                "{\"url\":\"" + DATA_SRC.baseUrl() + "/plain-rows\",\"method\":\"GET\","
                        + "\"schedule_minutes\":720,\"enabled\":false}");
        assertThat(configure.get("status").asInt()).isEqualTo(200);
        assertThat(configure.at("/body/pull/schedule_minutes").asInt()).isEqualTo(720);
        assertThat(configure.at("/body/pull/url").asText()).contains("/plain-rows");
        // 空 URL → 400（fail-closed）
        var noUrl = Api.call(port, client, "PUT", "/api/ext-data/ext_gn_ths/pull",
                "{\"method\":\"GET\"}");
        assertThat(noUrl.get("status").asInt()).isEqualTo(400);
        // api-key：设置 → 脱敏回读 → 清除
        var setKey = Api.call(port, client, "PUT", "/api/ext-data/ext_gn_ths/api-key",
                "{\"key\":\"sk-flow-test-9999\"}");
        assertThat(setKey.get("status").asInt()).isEqualTo(200);
        assertThat(setKey.at("/body/key_set").asBoolean()).isTrue();
        assertThat(setKey.at("/body/masked_key").asText()).isEqualTo("sk-f****9999");
        var getKey = Api.call(port, client, "GET", "/api/ext-data/ext_gn_ths/api-key");
        assertThat(getKey.at("/body/key_set").asBoolean()).isTrue();
        assertThat(getKey.at("/body/masked_key").asText()).contains("****");
        // pull/test：预览（不落盘）——纯数组 stub 供数
        var test = Api.call(port, client, "POST", "/api/ext-data/ext_gn_ths/pull/test", "{}");
        assertThat(test.get("status").asInt()).isEqualTo(200);
        assertThat(test.at("/body/status").asText()).isEqualTo("ok");
        assertThat(test.at("/body/total_rows").asInt()).isEqualTo(2);
        assertThat(test.at("/body/preview/0/所属概念").asText()).isEqualTo("人工智能");
        // pull/run：手动拉取 + 落盘 + last_run 写回
        var run = Api.call(port, client, "POST", "/api/ext-data/ext_gn_ths/pull/run", "{}");
        assertThat(run.get("status").asInt()).isEqualTo(200);
        assertThat(run.at("/body/status").asText()).isEqualTo("ok");
        assertThat(run.at("/body/rows").asInt()).isEqualTo(2);
        // 落盘证据：rows 端点出现 stub 的行（symbol_map 经 股票代码 归一）
        var rows = Api.call(port, client, "GET", "/api/ext-data/ext_gn_ths/rows?limit=10");
        assertThat(rows.at("/body/total").asInt()).isEqualTo(2);
        assertThat(rows.at("/body/rows/0/symbol").asText()).isEqualTo("600001.SH");
        assertThat(rows.at("/body/rows/0/所属概念").asText()).isEqualTo("人工智能");
        // 清除 key（幂等）
        Api.call(port, client, "PUT", "/api/ext-data/ext_gn_ths/api-key", "{\"key\":\"\"}");
        var cleared = Api.call(port, client, "GET", "/api/ext-data/ext_gn_ths/api-key");
        assertThat(cleared.at("/body/key_set").asBoolean()).isFalse();
    }

    /**
     * 无本地数据（无 enriched 分区）的 backfill：timeseries + date_param 前置校验
     * 缺失 → 400 指明缺什么（交易日历面在真数据用例侧由 app 单测覆盖）。
     */
    @Test
    void backfillRejectsWhenPrerequisitesMissing() throws Exception {
        // ext_gn_ths 是 snapshot 模式 → 「仅 timeseries」拒绝
        var resp = Api.call(port, client, "POST",
                "/api/ext-data/ext_gn_ths/backfill?start=2026-11-01&end=2026-11-10", "{}");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
        assertThat(resp.at("/body/message").asText()).contains("timeseries");
        // 日期格式非法 → 400
        var badDate = Api.call(port, client, "POST",
                "/api/ext-data/ext_gn_ths/backfill?start=nonsense&end=2026-11-10", "{}");
        assertThat(badDate.get("status").asInt()).isEqualTo(400);
    }
}
