package com.cosine.stock;

import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 热力图 HTTP 面（票 M8-03）：未登录 401、登录 200 契约形状（sectors 数组/温度
 * 数值/降级三字段）、非法 tag 400。FuyaoClient 以 @Primary 桩替换（hermetic，
 * EventApiFlowTest 同款）+ {@code @DynamicPropertySource FUYAO_API_KEY=test-key}。
 *
 * <p>单一上下文限制：无 key 降级形态需另一 Spring 上下文（FUYAO_API_KEY 缺省），
 * 本类按票面选择「直接断言有 key 形态」落地；无 key degraded 面由 app 模块
 * HeatmapQryExeTest.noKeyDegradedWithZeroUpstreamCalls 覆盖（票05 e2e 补双形态）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeatmapApiFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("heatmap-m8-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("FUYAO_API_KEY", () -> "test-key");   // 走到 @Primary 桩 client
    }

    @TestConfiguration
    static class Stubs {

        /** THS 板块桩：目录两板块 + 快照仅一行有行情（缺失行剔除可在 HTTP 面断言）。 */
        @Bean
        @Primary
        FuyaoClient stubFuyao() {
            return new FuyaoClient(null, null) {
                @Override
                public Optional<JsonNode> thsIndexCatalog(String apiKey, String tag) {
                    return tree("{\"timestamp\": 1757400000000, \"item\": ["
                            + "{\"thscode\": \"881101.TI\", \"name\": \"白酒\"},"
                            + "{\"thscode\": \"881102.TI\", \"name\": \"银行\"}]}");
                }

                @Override
                public Optional<JsonNode> thsIndexConstituents(String apiKey, String indexCode) {
                    return Optional.empty();
                }

                @Override
                public Optional<JsonNode> thsIndexSnapshot(String apiKey, List<String> indexCodes) {
                    return tree("{\"timestamp\": null, \"item\": ["
                            + "{\"thscode\": \"881101.TI\", \"last_price\": 100.0,"
                            + " \"price_change_ratio_pct\": 1.74}]}");
                }
            };
        }

        Optional<JsonNode> tree(String json) {
            try {
                return Optional.of(new ObjectMapper().readTree(json));
            } catch (Exception e) {
                return Optional.empty();
            }
        }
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

    static HttpClient admin;

    @BeforeAll
    void loginUsers() throws Exception {
        admin = Api.loginClient(port, "heatmap_admin");   // 首个注册用户自动 ADMIN
    }

    /**
     * 用户体系 v2 契约反转：热力图 GET 为公共只读面（匿名 200，密钥链走
     * resolveForPublic 系统降级），docs/user-system.md 公共矩阵。
     */
    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET", "/api/heatmap/sectors?tag=industry")
                .get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void sectorsContractShapeWithStubData() throws Exception {
        JsonNode resp = Api.call(port, admin, "GET", "/api/heatmap/sectors?tag=industry");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/degraded").asBoolean()).isFalse();
        assertThat(resp.at("/body/tag").asText()).isEqualTo("industry");
        assertThat(resp.at("/body/generated_at").asText()).isNotBlank();
        assertThat(resp.at("/body/note").asText()).contains("成分下钻待后续");

        JsonNode sectors = resp.at("/body/sectors");
        assertThat(sectors.isArray()).isTrue();
        assertThat(sectors.size()).as("快照缺失行（881102.TI）被剔除").isEqualTo(1);
        JsonNode liquor = sectors.get(0);
        assertThat(liquor.get("name").asText()).isEqualTo("白酒");
        assertThat(liquor.get("code").asText()).isEqualTo("881101.TI");
        assertThat(liquor.get("temp").isNumber()).as("温度为数值").isTrue();
        assertThat(liquor.get("temp").asDouble()).isEqualTo(liquor.get("change_pct").asDouble());
        assertThat(liquor.get("member_count").isNull()).isTrue();
        assertThat(liquor.get("top_gainer").isNull()).isTrue();
        assertThat(liquor.get("top_loser").isNull()).isTrue();
    }

    @Test
    @Order(3)
    void invalidTagRejectedWithDefault400Face() throws Exception {
        JsonNode bad = Api.call(port, admin, "GET", "/api/heatmap/sectors?tag=bogus");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        assertThat(bad.at("/body/errCode").asText()).isEqualTo("HEAT-001");
    }

    @Test
    @Order(4)
    void tagCaseInsensitiveNormalized() throws Exception {
        JsonNode resp = Api.call(port, admin, "GET", "/api/heatmap/sectors?tag=INDUSTRY");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/tag").asText()).as("归一化回显小写").isEqualTo("industry");
        assertThat(resp.at("/body/degraded").asBoolean()).isFalse();
    }
}
