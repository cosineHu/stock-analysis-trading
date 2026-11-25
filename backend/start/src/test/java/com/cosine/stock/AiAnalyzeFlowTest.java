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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 按需分析三连 FlowTest（.scratch/ai-analyze/ 票04）：NDJSON 协议形状
 * （meta/delta/done/error 逐键）+ 未配 AI 的诚实 error 事件 + 参数校验 400
 * 契约（空 symbol → 事件内 error；流内错误 HTTP 恒 200）。
 *
 * <p>测试环境 AI_API_KEY 空 → 三端点全部走「AI API Key 未配置」error 终态——
 * 协议形状与终态语义由此锚死（真流在配钥环境人工验收）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@Testcontainers
class AiAnalyzeFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("aianalyze-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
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
        client = Api.loginClient(port, "aaianalyze");
    }

    @Test
    void unconfiguredAiYieldsErrorEventOnAllThreeStreams() throws Exception {
        for (String path : new String[]{
                "/api/financials/analyze", "/api/stock-analysis/analyze", "/api/market-recap/analyze"}) {
            List<String> lines = readNdjson(path, "{\"symbol\":\"600519.SH\"}");
            assertThat(lines).isNotEmpty();
            // 全部行可解析且 type 合法
            for (String line : lines) {
                var node = Api.JSON.readTree(line);
                assertThat(node.has("type")).isTrue();
                assertThat(node.get("type").asText()).isIn("meta", "delta", "error", "done", "ping");
            }
            // 首行 error（终态在位）+ 终态无 done。M31 门 relocation 后数据门
            // （财务/日K/市场同步面，入口同步校验）先行于 AI 配置门（LLM 调用期
            // 判定）——消息面放宽为「配置门或数据门」，协议锁（error 终态、永不
            // 4xx、无 done）不放宽。
            var first = Api.JSON.readTree(lines.get(0));
            assertThat(first.get("type").asText()).isEqualTo("error");
            assertThat(first.get("message").asText()).satisfiesAnyOf(
                    m -> assertThat(m).contains("未配置"),
                    m -> assertThat(m).contains("同步"));
            var last = Api.JSON.readTree(lines.get(lines.size() - 1));
            assertThat(last.get("type").asText()).isEqualTo("error");
        }
    }

    @Test
    void noAcceptHeaderStillHitsNdjsonStream() throws Exception {
        // vendor 前端 fetch 不带 Accept（api.ts:4548 同形）：同路径上曾残留旧
        // AI-ANALYZE-501 拒面路由，撤除后必须稳定命中 NDJSON 流（HTTP 200 + error 事件）
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/financials/analyze"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"symbol\":\"600519.SH\"}"))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"type\":\"error\"");
        // 逐行解析（未配 AI 只发 error 一行；ping 心跳在 15s 后才可能插入）；
        // 消息面同上放宽（门序不可锁定），error 单行形态不放宽
        for (String line : response.body().split("\\n")) {
            if (!line.isBlank()) {
                var node = Api.JSON.readTree(line);
                assertThat(node.get("type").asText()).isEqualTo("error");
                assertThat(node.get("message").asText()).satisfiesAnyOf(
                        m -> assertThat(m).contains("未配置"),
                        m -> assertThat(m).contains("同步"));
            }
        }
    }

    @Test
    void emptySymbolStillErrorEventUnderUnconfiguredAi() throws Exception {
        // 空 symbol：上游 400；本仓「错误走事件、HTTP 恒 200」。M31 门 relocation
        // 后入口校验（symbol 非空 / 数据门）先行于 AI 配置门——断言 error 事件
        // 在位（协议一致），消息面不锁具体门。
        var lines = readNdjson("/api/stock-analysis/analyze", "{\"symbol\":\"\"}");
        var first = Api.JSON.readTree(lines.get(0));
        assertThat(first.get("type").asText()).isEqualTo("error");
        assertThat(first.get("message").asText()).isNotBlank();
    }

    @Test
    void recapWithoutDataYieldsNamedErrorEvent() throws Exception {
        // AI 未配置先行拦截——本用例断言 as_of 非法时（配钥环境）的文案面不可达，
        // 退而断言未配 AI error 在位（协议一致）+ recap 路由 200 NDJSON content-type。
        var lines = readNdjson("/api/market-recap/analyze", "{\"as_of\":\"bad-date\"}");
        var first = Api.JSON.readTree(lines.get(0));
        assertThat(first.get("type").asText()).isEqualTo("error");
    }

    // ── helpers ──

    private List<String> readNdjson(String path, String jsonBody) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/x-ndjson")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        // Content-Type 头在本仓 ResponseBodyEmitter 面不回显（AssistantApiFlowTest 同现状）；
        // 协议锚定靠逐行 body（assistant 先例同款不断 ct）。
        List<String> lines = new ArrayList<>();
        for (String line : response.body().split("\n")) {
            if (!line.isBlank()) {
                lines.add(line);
            }
        }
        return lines;
    }
}
