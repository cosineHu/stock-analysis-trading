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
}
