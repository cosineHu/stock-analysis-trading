package com.cosine.stock.app.ai.executor;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.client.exception.LlmErrors;
import com.cosine.stock.infrastructure.storage.llm.LlmUsageLogStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * LLM 连通性测试（票16 AC3/AC5）：对该配置发一次最小补全（1 token "ping"），
 * 度量时延，调用流水入 ai_usage_logs（usage 缺失记 NULL）。
 * 走普通 HTTP（OpenAI chat/completions 形状），与 WireMock 假端点可独立验约；
 * api_key 只进 Authorization 头，绝不入日志、响应或流水表。
 */
@Component
public class LlmTestExe {

    public record TestResult(boolean ok, String reply, String error, long latencyMs) {
    }

    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_SNIPPET = 200;

    private final LlmConfigStore configStore;
    private final UserSecretProvider secretProvider;
    private final LlmUsageLogStore usageLogs;
    private final WebClient webClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public LlmTestExe(LlmConfigStore configStore,
                      UserSecretProvider secretProvider,
                      LlmUsageLogStore usageLogs) {
        this.configStore = configStore;
        this.secretProvider = secretProvider;
        this.usageLogs = usageLogs;
        this.webClient = WebClient.builder().build();
    }

    /** 测试指定配置；配置不存在/未启用 → LLM-003（400）。失败以 ok=false 表达，不向客户端抛 500。 */
    public TestResult test(long userId, long configId) {
        LlmConfigStore.Snapshot config = configStore.findById(userId, configId)
                .orElseThrow(() -> LlmErrors.configNotFound(configId));
        String apiKey = secretProvider.plainValue(userId, LlmConfigStore.secretProviderKey(configId))
                .orElse(null);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", config.modelName());
        payload.put("messages", List.of(Map.of("role", "user", "content", "ping")));
        payload.put("max_tokens", 1);
        payload.put("stream", false);

        long start = System.nanoTime();
        RawResponse raw;
        try {
            raw = webClient.post()
                    .uri(config.baseUrl() + "/chat/completions")
                    .headers(headers -> {
                        if (apiKey != null && !apiKey.isBlank()) {
                            headers.setBearerAuth(apiKey);
                        }
                    })
                    .header("Content-Type", "application/json")
                    .bodyValue(payload)
                    .exchangeToMono(response -> response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(body -> new RawResponse(response.statusCode().value(), body)))
                    .block(CALL_TIMEOUT);
        } catch (Exception e) {
            long latencyMs = elapsedMs(start);
            recordUsage(userId, config, null, latencyMs);
            return new TestResult(false, null, safeError(e.getMessage()), latencyMs);
        }
        long latencyMs = elapsedMs(start);

        if (raw.status() < 200 || raw.status() >= 300) {
            recordUsage(userId, config, null, latencyMs);
            return new TestResult(false, null,
                    "HTTP " + raw.status() + ": " + snippet(raw.body()), latencyMs);
        }
        try {
            JsonNode body = objectMapper.readTree(raw.body());
            String reply = body.path("choices").path(0).path("message").path("content").asText(null);
            if (reply == null || reply.isEmpty()) {
                recordUsage(userId, config, null, latencyMs);
                return new TestResult(false, null, "LLM 返回空响应（检查端点与模型名）", latencyMs);
            }
            JsonNode usage = body.path("usage");
            recordUsage(userId, config,
                    usage.isMissingNode() ? null : new int[]{
                            usage.path("prompt_tokens").asInt(0),
                            usage.path("completion_tokens").asInt(0),
                            usage.path("total_tokens").asInt(0)},
                    latencyMs);
            return new TestResult(true, snippet(reply), null, latencyMs);
        } catch (Exception e) {
            recordUsage(userId, config, null, latencyMs);
            return new TestResult(false, null, "响应非合法 JSON: " + snippet(raw.body()), latencyMs);
        }
    }

    private void recordUsage(long userId, LlmConfigStore.Snapshot config,
                             int[] tokens, long latencyMs) {
        usageLogs.record(new LlmUsageLogStore.UsageEntry(
                userId, config.providerType(), config.modelName(), config.purpose().name(),
                tokens == null ? null : tokens[0],
                tokens == null ? null : tokens[1],
                tokens == null ? null : tokens[2],
                latencyMs));
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /** 响应/错误片段脱敏：去控制字符 + 截断，绝不含请求头（api_key 只在头里）。 */
    private static String snippet(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.replaceAll("\\p{Cntrl}", " ").trim();
        return cleaned.length() <= MAX_SNIPPET ? cleaned : cleaned.substring(0, MAX_SNIPPET);
    }

    private static String safeError(String message) {
        return message == null ? "调用失败" : snippet(message);
    }

    private record RawResponse(int status, String body) {
    }
}
