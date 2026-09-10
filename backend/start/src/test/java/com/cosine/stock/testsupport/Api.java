package com.cosine.stock.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FlowTest 共用 HTTP 小工具（票 M6-01，架构评审候选 4）：loginClient/call
 * 信封/SSE 采集器此前在 19+ 个 FlowTest 各自拷贝（约 900 行），收拢为单点。
 *
 * <p>迁移口径：领域种子与断言留在各 FlowTest；本类只承载跨域同构的 HTTP
 * 面惯例——登录链（register 忽略已存在 + login 断言 200）、
 * {@code {"status":int,"body":JsonNode}} 信封 call、终态断流 SSE 读取。
 * e2e-*.mjs 不经本类（独立留证特性）。
 */
public final class Api {

    /** 各 FlowTest 此前各自的 JSON 常量同款。 */
    public static final ObjectMapper JSON = new ObjectMapper();

    /** SSE 终态等待缺省上限（MiningApiFlowTest 原值：冷启动首跑为等待主耗时）。 */
    public static final long SSE_TIMEOUT_MILLIS = 600_000;

    private Api() {
    }

    /** CookieManager + 10s 连接超时（loginClient 同款裸客户端；未登录面用它）。 */
    public static HttpClient newClient() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** 注册（已存在则 400 忽略）+ 登录断言 200，返回带会话的 client。惯用密码 secret123。 */
    public static HttpClient loginClient(int port, String username) throws Exception {
        return loginClient(port, username, "secret123");
    }

    public static HttpClient loginClient(int port, String username, String password) throws Exception {
        HttpClient client = newClient();
        call(port, client, "POST", "/api/auth/register",
                "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
        JsonNode login = call(port, client, "POST", "/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
        if (login.get("status").asInt() != 200) {
            throw new IllegalStateException("login failed for " + username);
        }
        return client;
    }

    /** {@link #call(int, HttpClient, String, String, String)} 无请求体形态。 */
    public static JsonNode call(int port, HttpClient client, String method, String path)
            throws Exception {
        return call(port, client, method, path, null);
    }

    /**
     * JSON API 调用信封：返回 {@code {"status":<http 状态>, "body":<响应体 JsonNode>}}
     * （空响应体 → body 为 null 节点）。支持 GET/POST/PUT/DELETE/PATCH，
     * 其余方法名抛 IllegalArgumentException（fail-closed，防拼错静默变 GET）。
     */
    public static JsonNode call(int port, HttpClient client, String method, String path,
                                String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        String body = jsonBody == null ? "" : jsonBody;
        builder = switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body));
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(body));
            case "PATCH" -> builder.method("PATCH", HttpRequest.BodyPublishers.ofString(body));
            default -> throw new IllegalArgumentException(method);
        };
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String bodyField = raw.body() == null || raw.body().isEmpty() ? "null" : raw.body();
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + bodyField + "}");
    }

    /** SSE 采集结果：event 名序列 / data 载荷序列 / 最后一次 id 游标（无则 "0"）。 */
    public record SseRun(List<String> eventNames, List<String> payloads, String lastEventId) {
    }

    /** 终态事件集形态（MiningApiFlowTest 原实现提参）。 */
    public static SseRun readSseUntilTerminal(HttpClient client, String url, Long lastEventId,
                                              Set<String> terminalEvents) throws Exception {
        return readSseUntilTerminal(client, url, lastEventId, terminalEvents::contains,
                SSE_TIMEOUT_MILLIS);
    }

    /**
     * SSE 读取（MiningApiFlowTest 原实现提参）：event:/data:/id: 行解析到终态事件
     * 即断流返回；可携 Last-Event-ID 游标续传。断言连接 200，超时（缺省 600s）抛错。
     */
    public static SseRun readSseUntilTerminal(HttpClient client, String url, Long lastEventId,
                                              Predicate<String> isTerminal, long timeoutMillis)
            throws Exception {
        List<String> names = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        String lastId = null;
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "text/event-stream").GET();
        if (lastEventId != null) {
            builder.header("Last-Event-ID", String.valueOf(lastEventId));
        }
        HttpResponse<InputStream> resp = client.send(builder.build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(resp.statusCode()).as("SSE 200").isEqualTo(200);
        try (InputStream in = resp.body();
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            String eventName = null;
            long deadline = System.currentTimeMillis() + timeoutMillis;
            while ((line = reader.readLine()) != null) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError("SSE " + timeoutMillis + "ms 未收流: " + names);
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    payloads.add(line.substring("data:".length()).trim());
                } else if (line.startsWith("id:")) {
                    lastId = line.substring("id:".length()).trim();
                } else if (line.isEmpty() && eventName != null) {
                    names.add(eventName);
                    if (isTerminal.test(eventName)) {
                        break;
                    }
                    eventName = null;
                }
            }
        }
        return new SseRun(names, payloads, lastId == null ? "0" : lastId);
    }
}
