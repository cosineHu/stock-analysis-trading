package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 设置页新五页签 parity 面（上游 Settings.tsx TABS：api-tokens / import /
 * definitions / pages / about）：挂载期 GET 零 404 且诚实空形（键在位、空集）；
 * 无数据面的机制性写操作一律语义 400（PANEL-001，非 404 噪音）；空集存储
 * 按 id 定位诚实 404（PANEL-NF）；管理面收口 anyRequest.authenticated（游客 401）。
 * about 页签仅消费既有 /api/data/version（无新端点），此处顺带回归。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class SettingsTabsParityFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("settings-tabs");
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
    void login() throws Exception {
        client = Api.loginClient(port, "stabs");
    }

    /** api-tokens / definitions / pages 页签挂载期 GET：零 404、诚实空集、形状键在位。 */
    @Test
    void mountedGetsReturnHonestEmptyShapes() throws Exception {
        // api-tokens 页签：{tokens: []}
        var tokens = Api.call(port, client, "GET", "/api/settings/api-tokens");
        assertThat(tokens.get("status").asInt()).isEqualTo(200);
        assertThat(tokens.get("body").get("tokens").isArray()).isTrue();
        assertThat(tokens.get("body").get("tokens").size()).isEqualTo(0);

        // definitions 页签：目录 {items: []} + 资源清单 {items: []} + 仓位策略空表
        var defs = Api.call(port, client, "GET", "/api/definitions");
        assertThat(defs.get("status").asInt()).isEqualTo(200);
        assertThat(defs.get("body").get("items").isArray()).isTrue();
        assertThat(defs.get("body").get("items").size()).isEqualTo(0);

        var res = Api.call(port, client, "GET", "/api/definitions/resources");
        assertThat(res.get("status").asInt()).isEqualTo(200);
        assertThat(res.get("body").get("items").isArray()).isTrue();
        assertThat(res.get("body").get("items").size()).isEqualTo(0);

        var policies = Api.call(port, client, "GET", "/api/backtest/position-policies");
        assertThat(policies.get("status").asInt()).isEqualTo(200);
        assertThat(policies.get("body").get("policies").isArray()).isTrue();
        assertThat(policies.get("body").get("policies").size()).isEqualTo(0);
        assertThat(policies.get("body").get("errors").isObject()).isTrue();

        var templates = Api.call(port, client, "GET", "/api/backtest/position-policies/templates");
        assertThat(templates.get("status").asInt()).isEqualTo(200);
        assertThat(templates.get("body").get("templates").isArray()).isTrue();
        assertThat(templates.get("body").get("templates").size()).isEqualTo(0);

        // pages 页签：ext-pages 空清单（裸数组）+ 源码 namespaces 空表（裸数组）
        var pages = Api.call(port, client, "GET", "/api/ext-pages");
        assertThat(pages.get("status").asInt()).isEqualTo(200);
        assertThat(pages.get("body").isArray()).isTrue();
        assertThat(pages.get("body").size()).isEqualTo(0);

        var namespaces = Api.call(port, client, "GET", "/api/ext-pages/import-source/namespaces");
        assertThat(namespaces.get("status").asInt()).isEqualTo(200);
        assertThat(namespaces.get("body").isArray()).isTrue();
        assertThat(namespaces.get("body").size()).isEqualTo(0);

        // import 页签「已安装扩展」视图：扩展包空清单（裸数组）
        var packs = Api.call(port, client, "GET", "/api/extension-packages");
        assertThat(packs.get("status").asInt()).isEqualTo(200);
        assertThat(packs.get("body").isArray()).isTrue();
        assertThat(packs.get("body").size()).isEqualTo(0);
    }

    /** 空集存储按 id 定位：一律诚实 404（PANEL-NF），不虚报存在性。 */
    @Test
    void emptyStoreIdLookupsAreHonest404() throws Exception {
        List<String> cases = List.of(
                "DELETE:/api/settings/api-tokens/tok_1",
                "GET:/api/analysis-menus/menu_1",
                "DELETE:/api/analysis-menus/menu_1",
                "GET:/api/backtest/position-policies/equal_weight",
                "DELETE:/api/backtest/position-policies/equal_weight",
                "PUT:/api/ext-pages/demo/manifest",
                "PUT:/api/ext-pages/demo/enabled",
                "DELETE:/api/ext-pages/demo",
                "POST:/api/extension-packages/pack_1/manage",
                "GET:/api/pages-admin/backups/page-20260101.zip");
        for (String c : cases) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, client, parts[0], parts[1], "{}");
            assertThat(resp.get("status").asInt()).as("%s 应 404", c).isEqualTo(404);
            assertThat(resp.get("body").get("errCode").asText()).as("%s 错误码", c).isEqualTo("PANEL-NF");
        }
    }

    /** 无数据面的机制性写操作：语义 400（PANEL-001），不再裸 404。 */
    @Test
    void mechanismWritesAreSemantic400() throws Exception {
        List<String> cases = List.of(
                // api-tokens：签发面
                "POST:/api/settings/api-tokens",
                // definitions：冒烟 + 资源迁移
                "POST:/api/definitions/smoke",
                "POST:/api/definitions/resources/inspect",
                "POST:/api/definitions/resources/export/preview",
                "POST:/api/definitions/resources/export",
                "POST:/api/definitions/resources/apply",
                // definitions：仓位策略保存/校验
                "POST:/api/backtest/position-policies",
                "POST:/api/backtest/position-policies/validate",
                // pages：菜单持久化 + 偏好覆写 + 页面插件运行时 + pages-admin
                "POST:/api/analysis-menus/menu_1",
                "PUT:/api/settings/preferences/nav-order",
                "PUT:/api/settings/preferences/nav-hidden",
                "POST:/api/ext-pages/upload",
                "POST:/api/ext-pages/import-source",
                "POST:/api/ext-pages/import-source/from-project",
                "DELETE:/api/pages-admin/source-extensions/ns_1",
                // import：扩展包 + 导入中心 + 源码包 + 配置备份
                "POST:/api/extension-packages/install",
                "POST:/api/extension-packages/frontend",
                "POST:/api/import-center/inspect",
                "POST:/api/import-center/page",
                "POST:/api/import-center/project",
                "POST:/api/custom/source-packages/inspect",
                "POST:/api/custom/source-packages/install",
                "GET:/api/config-backup/export",
                "POST:/api/config-backup/inspect",
                "POST:/api/config-backup/apply");
        for (String c : cases) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, client, parts[0], parts[1], "{}");
            assertThat(resp.get("status").asInt()).as("%s 应语义 400", c).isEqualTo(400);
            assertThat(resp.get("body").get("errCode").asText()).as("%s 错误码", c).isEqualTo("PANEL-001");
        }
    }

    /** POST /api/analysis-menus/reorder（上游 api.ts 契约为 POST）：幂等 no-op 回 {items: []}。 */
    @Test
    void analysisMenusReorderPostIsIdempotentNoop() throws Exception {
        var resp = Api.call(port, client, "POST", "/api/analysis-menus/reorder",
                "{\"ids\":[\"a\",\"b\"]}");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.get("body").get("items").isArray()).isTrue();
        assertThat(resp.get("body").get("items").size()).isEqualTo(0);
    }

    /** 管理面收口 anyRequest.authenticated：游客零会话 401（开放接口管理面仅 UI 会话可达）。 */
    @Test
    void guestIsRejectedFromPanelSurface() throws Exception {
        List<String> cases = List.of(
                "GET:/api/settings/api-tokens",
                "GET:/api/ext-pages",
                "GET:/api/definitions",
                "GET:/api/backtest/position-policies",
                "GET:/api/extension-packages");
        for (String c : cases) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, Api.newClient(), parts[0], parts[1]);
            assertThat(resp.get("status").asInt()).as("guest %s 应 401", c).isEqualTo(401);
        }
    }

    /** about 页签回归：版本面复用既有 /api/data/version（无新端点缺口）。 */
    @Test
    void aboutTabVersionSurfaceExists() throws Exception {
        var resp = Api.call(port, client, "GET", "/api/data/version");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.get("body").has("version")).isTrue();
    }
}
