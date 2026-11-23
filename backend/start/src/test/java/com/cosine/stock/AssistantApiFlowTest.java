package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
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
 * AI 助手 API（TSP {@code app/custom/assistant/} 六端点对偶）。
 *
 * <p>守三件最容易回归的事：
 * <ol>
 *   <li><b>NDJSON wire 格式</b>——前端手写 {@code split('\n') + JSON.parse}，
 *       用 SSE 帧（{@code event:/data:}）它会解析失败并静默丢弃每一行；</li>
 *   <li><b>{@code activeId} 是 camelCase</b>——按 snake 读写会静默丢活跃会话；</li>
 *   <li><b>未知 decision 必须 404</b>——前端靠非 2xx 把确认卡置为 denied，
 *       返 200 会让卡片一直挂着。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class AssistantApiFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("assistant-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        // AI_* 全清 → assistant /status configured=false（要断言的降级路径）。
        // 但 agentscope starter 的 openAIChatModel 要求 agentscope.openai.model-name 非空，
        // 置空 AI_MODEL_NAME 会让整个上下文装配失败（AiPingUnconfiguredTest 同款处理：
        // 只清 key/base-url，model-name 留值给 starter）。
        registry.add("AI_API_KEY", () -> "");
        registry.add("AI_BASE_URL", () -> "");
        registry.add("AI_MODEL_NAME", () -> "test-model");
        registry.add("agentscope.openai.model-name", () -> "test-model");
        registry.add("agentscope.openai.api-key", () -> "test-key");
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
        client = Api.loginClient(port, "aassist");
    }

    @Test
    void statusReportsConfiguredAndSupportsTools() throws Exception {
        var body = Api.call(port, client, "GET", "/api/custom/assistant/status").get("body");
        assertThat(body.has("configured")).isTrue();
        assertThat(body.has("provider")).isTrue();
        assertThat(body.has("model")).isTrue();
        assertThat(body.has("supports_tools")).isTrue();
        assertThat(body.get("configured").isBoolean()).isTrue();
        assertThat(body.get("supports_tools").isBoolean()).isTrue();
        // 上游口径：supports_tools 与 configured 同值（能配置即支持工具调用）
        assertThat(body.get("supports_tools").asBoolean()).isEqualTo(body.get("configured").asBoolean());
    }

    @Test
    void suggestsCarryRenderableFields() throws Exception {
        var suggests = Api.call(port, client, "GET", "/api/custom/assistant/suggests")
                .at("/body/suggests");
        assertThat(suggests.isArray()).isTrue();
        assertThat(suggests.size()).isPositive();
        for (var item : suggests) {
            // 前端按 id 做 React key、按 label 渲染按钮、按 prompt 直接发送
            assertThat(item.path("id").asText()).isNotBlank();
            assertThat(item.path("label").asText()).isNotBlank();
            assertThat(item.path("prompt").asText()).isNotBlank();
        }
    }

    /** camelCase 往返：PUT 载荷用 activeId，GET 回 activeId。 */
    @Test
    void sessionsRoundTripKeepsActiveIdCamelCase() throws Exception {
        String payload = """
                {"sessions":[{"id":"s1","title":"第一个会话","createdAt":1730000000000,
                  "messages":[{"id":"m1","role":"user","content":"你好","ts":1}]}],
                 "activeId":"s1"}
                """;
        var saved = Api.call(port, client, "PUT", "/api/custom/assistant/sessions", payload);
        assertThat(saved.get("status").asInt()).isEqualTo(200);
        assertThat(saved.at("/body/ok").asBoolean()).isTrue();
        assertThat(saved.at("/body/sessions").asInt()).isEqualTo(1);

        var loaded = Api.call(port, client, "GET", "/api/custom/assistant/sessions").get("body");
        assertThat(loaded.has("activeId")).as("必须回 camelCase activeId").isTrue();
        assertThat(loaded.has("active_id")).as("不得回 snake_case").isFalse();
        assertThat(loaded.get("activeId").asText()).isEqualTo("s1");
        assertThat(loaded.at("/sessions/0/id").asText()).isEqualTo("s1");
        assertThat(loaded.at("/sessions/0/title").asText()).isEqualTo("第一个会话");
        // 消息形状原样透传（agents 只裁条数，不解读字段）
        assertThat(loaded.at("/sessions/0/messages/0/content").asText()).isEqualTo("你好");
    }

    @Test
    void sessionsTrimOversizePayload() throws Exception {
        StringBuilder sessions = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            if (i > 0) {
                sessions.append(',');
            }
            sessions.append("{\"id\":\"s").append(i).append("\",\"title\":\"t\",\"messages\":[]}");
        }
        var saved = Api.call(port, client, "PUT", "/api/custom/assistant/sessions",
                "{\"sessions\":[" + sessions + "],\"activeId\":\"s0\"}");
        assertThat(saved.at("/body/sessions").asInt()).as("裁剪到 20 个会话").isEqualTo(20);
        assertThat(Api.call(port, client, "GET", "/api/custom/assistant/sessions")
                .at("/body/sessions").size()).isEqualTo(20);
    }

    /**
     * PUT 是<b>整体覆盖</b>语义——不是增量合并。
     *
     * <p>这条不是「顺手测一下」，而是移动端必须做客户端合并的**前提约束**：
     * 移动端只持有自己那一条会话，若直接 PUT，服务端上其他设备写的会话会被
     * 整批删掉（实测：设备 B 存 2 条 → 设备 A PUT 1 条 → 只剩 1 条）。
     * 客户端侧的对策在 `frontend/mobile/src/lib/assistantSessions.ts`（先读
     * 远端、合并、再写回），有 11 个单测锁住。
     *
     * <p>本测试锁后端语义不变：如果哪天有人把 save 改成增量合并（按 id upsert），
     * 这条会红——那时客户端的合并逻辑就该重新评估，而不是留着两套合并互相打架。
     */
    @Test
    void sessionsPutIsFullOverwriteNotMerge() throws Exception {
        // 模拟「设备 B」写入两条
        Api.call(port, client, "PUT", "/api/custom/assistant/sessions",
                """
                {"sessions":[{"id":"devB-1","title":"B1","createdAt":1000,"messages":[]},
                             {"id":"devB-2","title":"B2","createdAt":2000,"messages":[]}],
                 "activeId":"devB-1"}
                """);
        assertThat(Api.call(port, client, "GET", "/api/custom/assistant/sessions")
                .at("/body/sessions").size()).isEqualTo(2);

        // 「设备 A」直接 PUT 单条 → 覆盖掉 B 的全部会话
        var saved = Api.call(port, client, "PUT", "/api/custom/assistant/sessions",
                """
                {"sessions":[{"id":"devA-1","title":"A1","createdAt":3000,"messages":[]}],
                 "activeId":"devA-1"}
                """);
        assertThat(saved.at("/body/sessions").asInt()).isEqualTo(1);

        var loaded = Api.call(port, client, "GET", "/api/custom/assistant/sessions").get("body");
        assertThat(loaded.at("/sessions").size())
                .as("后端是整体覆盖：B 的两条已被替换（客户端必须自行合并，见 assistantSessions.ts）")
                .isEqualTo(1);
        assertThat(loaded.at("/sessions/0/id").asText()).isEqualTo("devA-1");
        assertThat(loaded.get("activeId").asText()).isEqualTo("devA-1");
    }

    /** 未知/过期 callId → 404（前端据此把确认卡置 denied；200 会让它一直挂着）。 */
    @Test
    void unknownDecisionIs404() throws Exception {
        assertThat(Api.call(port, client, "POST",
                "/api/custom/assistant/actions/ghost/decision", "{\"approve\":true}")
                .get("status").asInt()).isEqualTo(404);
    }

    /**
     * 未配置 AI 时的对话流：仍是合法 NDJSON，首行 error(kind=no_key) 末行 done。
     * 这是用户当前部署最可能遇到的路径，必须优雅而不是 500 或空白流。
     */
    @Test
    @Timeout(90)
    void chatWithoutAiConfigYieldsNdjsonErrorThenDone() throws Exception {
        Api.NdjsonRun run = Api.readAssistantChat(client, port, """
                {"messages":[{"role":"user","content":"今天市场怎么样？"}]}
                """);
        assertThat(run.types()).containsExactly("error", "done");
        var error = run.first("error");
        assertThat(error.path("kind").asText()).isEqualTo("no_key");
        assertThat(error.path("message").asText()).contains("AI 未配置");
        assertThat(error.path("hint").asText()).as("引导到设置页").contains("settings");
        // wire 格式：逐行独立合法 JSON（无 SSE 帧头、无空行）
        for (String line : run.rawLines()) {
            assertThat(line).doesNotContain("event:").doesNotContain("data:");
        }
    }

    /** 空历史也要给结构化错误，而不是空流（前端会一直等）。 */
    @Test
    @Timeout(90)
    void chatWithEmptyHistoryStillTerminates() throws Exception {
        Api.NdjsonRun run = Api.readAssistantChat(client, port, "{\"messages\":[]}");
        assertThat(run.types()).endsWith("done");
        assertThat(run.types()).contains("error");
    }

    /** 页面上下文不影响协议形状（前端每次路由变化都会带 page）。 */
    @Test
    @Timeout(90)
    void chatAcceptsPageContext() throws Exception {
        Api.NdjsonRun run = Api.readAssistantChat(client, port, """
                {"messages":[{"role":"user","content":"你好"}],
                 "context":{"page":"选股","symbol":""}}
                """);
        assertThat(run.types()).containsExactly("error", "done");
    }

    /** 会话历史按用户隔离：另一个用户读不到 aassist 的会话。 */
    @Test
    void sessionsAreIsolatedPerUser() throws Exception {
        Api.call(port, client, "PUT", "/api/custom/assistant/sessions",
                "{\"sessions\":[{\"id\":\"mine\",\"title\":\"我的\",\"messages\":[]}],\"activeId\":\"mine\"}");
        HttpClient other = Api.loginClient(port, "aassist2");
        var loaded = Api.call(port, other, "GET", "/api/custom/assistant/sessions").get("body");
        assertThat(loaded.get("sessions").size()).isZero();
        assertThat(loaded.get("activeId").asText()).isEmpty();
    }

    /** 未登录 401（anyRequest().authenticated 收口）。 */
    @Test
    void requiresAuthentication() throws Exception {
        HttpClient anonymous = Api.newClient();
        assertThat(Api.call(port, anonymous, "GET", "/api/custom/assistant/status")
                .get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anonymous, "GET", "/api/custom/assistant/suggestions_probe")
                .get("status").asInt()).isEqualTo(401);
    }

    /** 端点全集在位（对表用：这 5 条应从 unported-live-baseline 消失）。 */
    @Test
    void allSixEndpointsMounted() throws Exception {
        List<String[]> gets = List.of(
                new String[]{"/api/custom/assistant/status"},
                new String[]{"/api/custom/assistant/suggests"},
                new String[]{"/api/custom/assistant/sessions"});
        for (String[] path : gets) {
            assertThat(Api.call(port, client, "GET", path[0]).get("status").asInt())
                    .as(path[0]).isEqualTo(200);
        }
        assertThat(Api.call(port, client, "PUT", "/api/custom/assistant/sessions", "{\"sessions\":[]}")
                .get("status").asInt()).isEqualTo(200);
        assertThat(Api.call(port, client, "POST", "/api/custom/assistant/actions/x/decision",
                "{\"approve\":false}").get("status").asInt()).isEqualTo(404);
    }

    /** 确认端点接受 approve 布尔（true 也走 404——注册表里没有该 callId）。 */
    @Test
    void decisionAcceptsBooleanBody() throws Exception {
        var resp = Api.call(port, client, "POST", "/api/custom/assistant/actions/none/decision",
                "{\"approve\":true}");
        assertThat(resp.get("status").asInt()).isEqualTo(404);
        assertThat(resp.at("/body/message").asText()).contains("不存在");
    }
}
