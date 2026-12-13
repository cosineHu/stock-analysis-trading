package com.cosine.stock;

import com.cosine.stock.infrastructure.storage.agent.AgentSessionRepository;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 研究 Agent 会话族 HTTP 面（票 M6-04，无 LLM 依赖面）：未登录 401、
 * 参数护栏 400 AGENT-001、AI 未配置 fail-closed 400 AGENT-LLM（引导报错不抛堆栈）、
 * 会话/事件路径定位不存在 404 AGENT-NF（隔离谓词：跨用户同 404）、列表形状。
 * 票 M8-04 增例：role_id 枚举校验（非法 → AGENT-001 先于 LLM 检查；合法角色
 * 不绕过 fail-closed）。
 * 真实 LLM 轮次链（事件流/落库/usage）走 e2e-research.mjs LLM 守卫分支（票 M6-06）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResearchSessionFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("research-m6-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        // fuyao MCP 指不可路由地址：即便误配 key 也只走快速拒连降级路径（hermetic）
        registry.add("app.ai.research.fuyao-mcp.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.ai.research.fuyao-mcp.connect-timeout-seconds", () -> "1");
        // vibe-trading MCP 同款（checkpoint §二十）：本地 sidecar 缺席 → 降级空注册
        registry.add("app.ai.research.vibe-mcp.url", () -> "http://127.0.0.1:1");
        registry.add("app.ai.research.vibe-mcp.connect-timeout-seconds", () -> "1");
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
    AgentSessionRepository sessions;

    @Autowired
    UserRepository users;

    static HttpClient alice;

    @BeforeAll
    void loginUsers() throws Exception {
        alice = Api.loginClient(port, "rsalice");
    }

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "POST", "/api/ai/research/sessions",
                "{\"message\":\"hi\"}").get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "GET", "/api/ai/research/sessions")
                .get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "GET", "/api/ai/research/sessions/someid")
                .get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "GET", "/api/ai/research/sessions/someid/events")
                .get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void createValidatesMessageFailClosed() throws Exception {
        JsonNode blank = Api.call(port, alice, "POST", "/api/ai/research/sessions",
                "{\"message\":\"   \"}");
        assertThat(blank.get("status").asInt()).isEqualTo(400);
        assertThat(blank.at("/body/errCode").asText()).isEqualTo("AGENT-001");

        String longMessage = "x".repeat(8_001);
        JsonNode tooLong = Api.call(port, alice, "POST", "/api/ai/research/sessions",
                "{\"message\":\"" + longMessage + "\"}");
        assertThat(tooLong.get("status").asInt()).isEqualTo(400);
        assertThat(tooLong.at("/body/errCode").asText()).isEqualTo("AGENT-001");
    }

    @Test
    @Order(3)
    void createFailsClosedWithGuidanceWhenLlmUnconfigured() throws Exception {
        // CI/本机测试 shell 无 AI_* 变量；若开发者本机导出了 AI_API_KEY 则跳过本例
        String key = System.getenv("AI_API_KEY");
        assumeTrue(key == null || key.isBlank(), "AI_API_KEY 已配置，跳过未配置分支");
        JsonNode resp = Api.call(port, alice, "POST", "/api/ai/research/sessions",
                "{\"message\":\"研究一下白酒板块\"}");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("AGENT-LLM");
        assertThat(resp.at("/body/detail").asText()).contains("AI_API_KEY");
    }

    @Test
    @Order(4)
    void pathLocalizationNotFoundHidesExistence() throws Exception {
        JsonNode detail = Api.call(port, alice, "GET", "/api/ai/research/sessions/nonexistent24");
        assertThat(detail.get("status").asInt()).isEqualTo(404);
        assertThat(detail.at("/body/errCode").asText()).isEqualTo("AGENT-NF");
        assertThat(detail.at("/body/detail").asText()).contains("nonexistent24");

        JsonNode otherUserPerspective = Api.call(port, alice, "POST",
                "/api/ai/research/sessions/aaaaaaaaaaaaaaaaaaaaaaaa/messages",
                "{\"message\":\"hi\"}");
        assertThat(otherUserPerspective.get("status").asInt()).isEqualTo(404);

        JsonNode events = Api.call(port, alice, "GET",
                "/api/ai/research/sessions/nonexistent24/events");
        assertThat(events.get("status").asInt()).isEqualTo(404);
    }

    @Test
    @Order(5)
    void listShapeEmptyForFreshUser() throws Exception {
        JsonNode list = Api.call(port, alice, "GET", "/api/ai/research/sessions?limit=5");
        assertThat(list.get("status").asInt()).isEqualTo(200);
        assertThat(list.at("/body/items").isArray()).isTrue();
        assertThat(list.at("/body/total").asInt()).isZero();
    }

    @Test
    @Order(7)
    void detailExposesPendingConfirmSlotHonestlyNull() throws Exception {
        // 挂起确认投影（补记七十九）：confirm_required 是 SSE 事件不落库，detail 面
        // 必须恒有 pending_confirm 键——无运行时/无挂起时如实 null（前端据此重建
        // 决策横幅；缺键会把「可能有挂起」误判成「一定没有」）。无 LLM 流程直接
        // 落一行会话（绕过 create 的 fail-closed），挂起面本就属进程内注册表。
        var aliceRow = users.findByUsername("rsalice").orElseThrow();
        sessions.insert("pctdetail01", aliceRow.getId(), "挂起投影形状", "system", "neutral");
        JsonNode detail = Api.call(port, alice, "GET", "/api/ai/research/sessions/pctdetail01");
        assertThat(detail.get("status").asInt()).isEqualTo(200);
        assertThat(detail.at("/body/session/title").asText()).isEqualTo("挂起投影形状");
        assertThat(detail.get("body").has("pending_confirm")).isTrue();
        assertThat(detail.at("/body/pending_confirm").isNull()).isTrue();
    }

    @Test
    @Order(6)
    void invalidRoleIdRejectedAsParamInvalid() throws Exception {
        // 票 M8-04：role_id 六值枚举校验（AGENT-001），且先于 LLM 配置检查——
        // 本例无 AI_API_KEY assumeTrue 守卫也恒成立（校验顺序：message → role → llm）
        JsonNode resp = Api.call(port, alice, "POST", "/api/ai/research/sessions",
                "{\"message\":\"研究一下白酒板块\",\"role_id\":\"trader\"}");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("AGENT-001");
        assertThat(resp.at("/body/detail").asText()).contains("trader");
    }

    @Test
    @Order(7)
    void validRoleStillFailsClosedWhenLlmUnconfigured() throws Exception {
        // 合法角色不绕过 AI fail-closed：role 校验（AGENT-001）通过后仍落在
        // LLM 配置检查（AGENT-LLM）——按实现顺序断言（票 M8-04）
        String key = System.getenv("AI_API_KEY");
        assumeTrue(key == null || key.isBlank(), "AI_API_KEY 已配置，跳过未配置分支");
        JsonNode resp = Api.call(port, alice, "POST", "/api/ai/research/sessions",
                "{\"message\":\"用价值投资视角研究长江电力\",\"role_id\":\"value\"}");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
        assertThat(resp.at("/body/errCode").asText()).isEqualTo("AGENT-LLM");
        assertThat(resp.at("/body/detail").asText()).contains("AI_API_KEY");
    }

    @Test
    @Order(8)
    void confirmReplyIdRequiredAndUnknownRequestNotFound() throws Exception {
        // HITL 确认回传（checkpoint §十九）无 LLM 依赖面：参数护栏先于一切（AGENT-001）；
        // 未知会话 404 AGENT-NF；未知会话上的任意 replyId 同 404（隔离谓词不泄露存在性）。
        // 真实挂起→决策→续轮链需 LLM 触发 RequireUserConfirmEvent，走 e2e LLM 守卫分支。
        JsonNode missing = Api.call(port, alice, "POST",
                "/api/ai/research/sessions/nonexistent24/confirm", "{\"approve\":true}");
        assertThat(missing.get("status").asInt()).isEqualTo(400);
        assertThat(missing.at("/body/errCode").asText()).isEqualTo("AGENT-001");

        JsonNode unknown = Api.call(port, alice, "POST",
                "/api/ai/research/sessions/nonexistent24/confirm",
                "{\"reply_id\":\"r1\",\"approve\":true}");
        assertThat(unknown.get("status").asInt()).isEqualTo(404);
        assertThat(unknown.at("/body/errCode").asText()).isEqualTo("AGENT-NF");

        JsonNode otherUser = Api.call(port, alice, "POST",
                "/api/ai/research/sessions/aaaaaaaaaaaaaaaaaaaaaaaa/confirm",
                "{\"reply_id\":\"r1\",\"approve\":false}");
        assertThat(otherUser.get("status").asInt()).isEqualTo(404);
    }

    @Test
    @Order(9)
    void malformedLastEventIdRejectedBeforeSessionLookup() throws Exception {
        for (String cursor : List.of("-1", "abc", " 1", "9223372036854775808")) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                            + "/api/ai/research/sessions/nonexistent24/events"))
                    .header("Last-Event-ID", cursor).GET().build();
            HttpResponse<String> response = alice.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("cursor=%s", cursor).isEqualTo(400);
        }
    }

    /** McpClientWrapper 抽象桩（app 模块注册表测试共用形状的独立实现）。 */
    static McpClientWrapper stubWrapper(String name) {
        return new McpClientWrapper(name) {
            @Override
            public Mono<Void> initialize() {
                return Mono.empty();
            }

            @Override
            public Mono<List<McpSchema.Tool>> listTools() {
                return Mono.just(List.of());
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments) {
                return Mono.empty();
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments,
                                                           Map<String, Object> meta) {
                return Mono.empty();
            }

            @Override
            public void close() {
            }
        };
    }
}
