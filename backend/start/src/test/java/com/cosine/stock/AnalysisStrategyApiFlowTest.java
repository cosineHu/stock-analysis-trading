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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M12-P1 周期→策略路由 API 面：
 * <ol>
 *   <li><b>/api/analysis-strategies</b>（DSA 分析框架库只读面）——15 套
 *       轻量行（无 instructions 大文本）；regime 标签过滤；详情含全文 +
 *       core_rules；未知名 400（不静默 200 空对象）；</li>
 *   <li><b>/api/regime/latest</b> 载荷契约——空历史 {row:null} 时
 *       {@code suggested_strategies} 必须是空数组而非键缺失（前端区块按
 *       length 判空渲染，键缺失会退回 undefined.length 崩）；</li>
 *   <li><b>与 /api/strategies（交易策略目录）域隔离</b>——两个面各自独立，
 *       互不串扰（同前缀不同域是本票最容易混的点）。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class AnalysisStrategyApiFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("analysis-strategy-s1");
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
        client = Api.loginClient(port, "astrat");
    }

    @Test
    void listReturnsFifteenLightRowsWithoutInstructions() throws Exception {
        var body = Api.call(port, client, "GET", "/api/analysis-strategies").get("body");
        assertThat(body.at("/total").asInt()).isEqualTo(15);
        assertThat(body.at("/strategies").size()).isEqualTo(15);
        var first = body.at("/strategies/0");
        for (String key : new String[]{"name", "display_name", "description",
                "category", "aliases", "market_regimes"}) {
            assertThat(first.has(key)).as("轻量行缺键 %s", key).isTrue();
        }
        assertThat(first.has("instructions")).as("列表行不得携带 instructions 大文本").isFalse();
    }

    @Test
    void regimeFilterNarrowsToMatchingAssets() throws Exception {
        var body = Api.call(port, client, "GET",
                "/api/analysis-strategies?regime=trending_up").get("body");
        int total = body.at("/total").asInt();
        assertThat(total).isEqualTo(4);   // YAML 实测：trending_up × 4
        for (int i = 0; i < total; i++) {
            assertThat(body.at("/strategies/" + i + "/market_regimes").toString())
                    .contains("trending_up");
        }
    }

    @Test
    void detailCarriesInstructionsAndCoreRulesWithAliasLookup() throws Exception {
        // 中文别名「趋势」命中 bull_trend（byNameOrAlias 语义）
        var body = Api.call(port, client, "GET",
                "/api/analysis-strategies/" + java.net.URLEncoder.encode("趋势",
                        java.nio.charset.StandardCharsets.UTF_8)).get("body");
        assertThat(body.at("/name").asText()).isEqualTo("bull_trend");
        assertThat(body.at("/instructions").asText()).isNotBlank();
        assertThat(body.at("/core_rules").isArray()).isTrue();
        assertThat(body.at("/core_rules").size()).isPositive();
    }

    @Test
    void unknownNameIsRejectedNotSilentEmpty() throws Exception {
        var resp = Api.call(port, client, "GET", "/api/analysis-strategies/no_such_strategy");
        assertThat(resp.get("status").toString()).matches("4\\d+");   // 4xx：未知名不 200
    }

    @Test
    void regimeLatestEmptyHistoryCarriesEmptySuggestedStrategies() throws Exception {
        // 空历史（本测试无 enriched 分区）→ row=null + suggested_strategies 空数组
        var body = Api.call(port, client, "GET", "/api/regime/latest").get("body");
        assertThat(body.has("suggested_strategies"))
                .as("载荷键必须恒在（前端按 length 判空）").isTrue();
        assertThat(body.at("/suggested_strategies").isArray()).isTrue();
        assertThat(body.at("/suggested_strategies").size()).isZero();
        assertThat(body.at("/row").isNull()).isTrue();
    }

    @Test
    void tradingStrategyCatalogStaysSeparateDomain() throws Exception {
        // /api/strategies（交易策略目录）与 /api/analysis-strategies 各自独立
        var trading = Api.call(port, client, "GET", "/api/strategies").get("body");
        assertThat(trading.has("strategies")).isTrue();
        var analysis = Api.call(port, client, "GET", "/api/analysis-strategies").get("body");
        // 交易目录行带 asset_type（etf/index），分析框架行带 market_regimes——键集互斥可辨
        assertThat(analysis.at("/strategies/0").has("market_regimes")).isTrue();
        assertThat(analysis.at("/strategies/0").has("asset_type")).isFalse();
    }
}
