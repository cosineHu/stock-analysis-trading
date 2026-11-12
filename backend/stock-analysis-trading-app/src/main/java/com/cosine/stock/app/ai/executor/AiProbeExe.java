package com.cosine.stock.app.ai.executor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 草稿配置连通性探测（TSP {@code /api/settings/ai/test} 对偶，
 * 对应上游 {@code probe_ai_config}）。
 *
 * <p><b>与「保存」解耦</b>：用表单当前值直接建临时客户端发一条最小请求，
 * 成功与否都不触碰任何持久化状态——上游注释记录的动机是「旧实现先保存再测试，
 * 测试失败时坏配置已经落盘并被状态栏展示为已连接」。
 *
 * <p><b>本仓语义差异</b>：AI 配置是 env 驱动（{@code AI_API_KEY} /
 * {@code AI_BASE_URL} / {@code AI_MODEL_NAME}），界面覆写明确 400。因此这里测的是
 * 「按给你的值能不能连通」，而**保存仍然不生效**——响应里用 {@code applied=false}
 * 与 {@code note} 如实说明，避免用户以为测试通了就等于改好了。
 *
 * <p>安全：api_key 只进 Authorization 头，不入日志/响应（错误片段脱敏后最多 200 字）。
 */
@Component
public class AiProbeExe {

    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(20);
    private static final int MAX_SNIPPET = 200;

    /** 探测结果：{@code ok=false} 时 {@code error} 有值，HTTP 仍 200（上游同口径）。 */
    public record ProbeResult(boolean ok, String model, String response, String error,
                              String errorType, boolean applied, String note) {
    }

    private final WebClient webClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String envApiKey;
    private final String envBaseUrl;
    private final String envModelName;

    public AiProbeExe(@Value("${AI_API_KEY:}") String envApiKey,
                      @Value("${AI_BASE_URL:}") String envBaseUrl,
                      @Value("${AI_MODEL_NAME:}") String envModelName) {
        // 自建 WebClient（与 LlmTestExe 同做法）：容器里没有 WebClient.Builder bean，
        // 注入它会拉起整个上下文失败。本探测只需最朴素的 POST，无自定义编解码需求。
        this.webClient = WebClient.builder().build();
        this.envApiKey = envApiKey == null ? "" : envApiKey.trim();
        this.envBaseUrl = envBaseUrl == null ? "" : envBaseUrl.trim();
        this.envModelName = envModelName == null ? "" : envModelName.trim();
    }

    /**
     * 探测草稿值。三参数都是「表单值，缺则回落 env」——与上游
     * {@code (req.api_key or "").strip() or secrets_store.get_ai_key()} 同口径。
     */
    public ProbeResult probe(String apiKey, String baseUrl, String model) {
        String key = firstNonBlank(apiKey, envApiKey);
        String url = firstNonBlank(baseUrl, envBaseUrl);
        String name = firstNonBlank(model, envModelName);

        if (key.isBlank()) {
            return fail("no_key", "未配置 API Key（表单与 AI_API_KEY 均为空）");
        }
        if (url.isBlank()) {
            return fail("base_url", "请先填写 API 地址（或用 AI_BASE_URL 配置）");
        }
        if (name.isBlank()) {
            return fail("model", "请先填写模型名称（或用 AI_MODEL_NAME 配置）");
        }

        String normalized = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", name);
        // 不带 max_tokens/温度等可选参数：规避 max_tokens 与 max_completion_tokens 的模型差异
        payload.put("messages", List.of(Map.of("role", "user", "content", "ping")));
        payload.put("stream", false);

        RawResponse raw;
        try {
            raw = webClient.post()
                    .uri(normalized + "/chat/completions")
                    .headers(headers -> headers.setBearerAuth(key))
                    .header("Content-Type", "application/json")
                    .bodyValue(payload)
                    .exchangeToMono(response -> response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(body -> new RawResponse(response.statusCode().value(), body)))
                    .block(CALL_TIMEOUT);
        } catch (Exception e) {
            return fail(transportType(e), snippet(String.valueOf(e.getMessage())));
        }
        if (raw == null) {
            return fail("empty", "上游无响应");
        }
        if (raw.status() < 200 || raw.status() >= 300) {
            return fail("http_" + raw.status(),
                    "HTTP " + raw.status() + ": " + snippet(raw.body()));
        }
        // 200 即证明鉴权/端点/模型可用——推理模型正文可能为空串（上游同判断）
        String text = "";
        try {
            JsonNode body = objectMapper.readTree(raw.body());
            text = body.path("choices").path(0).path("message").path("content").asText("");
        } catch (Exception ignored) {
            // 非标准响应体：200 已足够证明可达，正文缺失不影响结论
        }
        return new ProbeResult(true, name, snippet(text), null, null, false, notSaveableNote());
    }

    private ProbeResult fail(String errorType, String error) {
        return new ProbeResult(false, null, null, error, errorType, false, notSaveableNote());
    }

    /**
     * 本仓 AI 由 .env 驱动，界面覆写不生效——测试通了也不代表配置改好了。
     * 这句话必须随响应下发：否则用户会以为点「测试」成功就等于保存成功。
     */
    private static String notSaveableNote() {
        return "本部署 AI 配置由 .env 管理（AI_API_KEY / AI_BASE_URL / AI_MODEL_NAME），"
                + "测试仅验证连通性，保存改动不会生效。";
    }

    private static String firstNonBlank(String preferred, String fallback) {
        String value = preferred == null ? "" : preferred.trim();
        return value.isEmpty() ? (fallback == null ? "" : fallback) : value;
    }

    private static String transportType(Exception e) {
        String simple = e.getClass().getSimpleName();
        if (simple.contains("Timeout")) {
            return "timeout";
        }
        if (simple.contains("Connect") || simple.contains("SSL")) {
            return "connection";
        }
        return simple.isEmpty() ? "error" : simple;
    }

    /** 脱敏片段：去控制字符 + 截断（绝不回显请求头，api_key 只在头里）。 */
    private static String snippet(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.replaceAll("\\p{Cntrl}", " ").trim();
        return cleaned.length() <= MAX_SNIPPET ? cleaned : cleaned.substring(0, MAX_SNIPPET);
    }

    private record RawResponse(int status, String body) {
    }
}
