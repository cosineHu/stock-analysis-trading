package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.AgentErrors;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.app.ai.research.ResearchSessionExe;
import com.cosine.stock.app.ai.research.ResearchSessionRegistry;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.agent.AgentMessageRepository;
import com.cosine.stock.infrastructure.storage.agent.AgentSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 研究 Agent 会话端点（票 M6-04，spec Q5 只对话入口）：
 * POST /api/ai/research/sessions（创建+发起第一轮）/ POST /{id}/messages（续轮）/
 * GET 列表 / GET /{id} 历史（消息流回放）/ GET /{id}/events SSE（Last-Event-ID
 * 游标续传 + 15s 心跳，M4.5 mining events 泵同款）。
 * 错误码 AGENT-xxx（票 M6-01 注册表模式：AGENT-NF → 404 已登记）。
 */
@RestController
@RequestMapping("/api/ai/research")
public class ResearchTspController {

    /** SSE 轮询间隔/心跳（MiningTspController 同值）。 */
    /** Jackson2（testsupport 侧同源）仅用于 tool_calls JsonNode → Map 投影。 */
    private static final ObjectMapper TOOL_CALLS_JSON = new ObjectMapper();

    private static final long SSE_POLL_MILLIS = 200;
    private static final long SSE_HEARTBEAT_MILLIS = 15_000;

    private final ResearchSessionExe sessions;
    private final UserContextResolver users;

    public ResearchTspController(ResearchSessionExe sessions, UserContextResolver users) {
        this.sessions = sessions;
        this.users = users;
    }

    /**
     * 创建会话并发起第一轮：{message, title?, role_id?} → {id, key_source, role_id, turn}
     * （role_id 可选缺省 neutral，票 M8-04；未知 id 400 AGENT-001）。
     */
    @PostMapping("/sessions")
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        String message = str(body.get("message"));
        String title = str(body.get("title"));
        String roleId = str(body.get("role_id"));
        ResearchSessionExe.SessionStarted started = sessions.create(message, title, roleId);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", started.sessionId());
        resp.put("key_source", started.keySource());
        resp.put("role_id", started.roleId());
        resp.put("turn", started.turn());
        return resp;
    }

    /** 续轮：{message, role_id?} → {id, key_source, role_id, turn}（缺省沿用既有角色）。 */
    @PostMapping("/sessions/{id}/messages")
    public Map<String, Object> continueTurn(@PathVariable String id,
                                            @RequestBody Map<String, Object> body) {
        String message = str(body.get("message"));
        String roleId = str(body.get("role_id"));
        ResearchSessionExe.SessionStarted started = sessions.continueTurn(id, message, roleId);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", started.sessionId());
        resp.put("key_source", started.keySource());
        resp.put("role_id", started.roleId());
        resp.put("turn", started.turn());
        return resp;
    }

    /** 当前用户会话列表（新→旧）：{items:[...], total}。 */
    @GetMapping("/sessions")
    public Map<String, Object> list(@RequestParam(defaultValue = "20") int limit) {
        long userId = users.currentUserId();
        List<AgentSessionRepository.AgentSessionRow> rows = sessions.listMine(userId, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        for (AgentSessionRepository.AgentSessionRow row : rows) {
            items.add(sessionPayload(row));
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", items.size());
        return resp;
    }

    /** 会话历史（消息流回放）：{session:{...}, messages:[...]，tokens 随行}。 */
    @GetMapping("/sessions/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        long userId = users.currentUserId();
        AgentSessionRepository.AgentSessionRow row = sessions.requireOwned(userId, id);
        List<Map<String, Object>> messages = new ArrayList<>();
        for (AgentMessageRepository.AgentMessageRow msg : sessions.history(id)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", msg.id());
            m.put("turn", msg.turn());
            m.put("role", msg.role());
            m.put("content", msg.content());
            // Jackson3 会把 Jackson2 JsonNode 序列化为元数据垃圾（M5 投影同款坑）——转 Map
            m.put("tool_calls", msg.toolCalls() == null ? null
                    : TOOL_CALLS_JSON.convertValue(msg.toolCalls(), Object.class));
            m.put("prompt_tokens", msg.promptTokens());
            m.put("completion_tokens", msg.completionTokens());
            m.put("total_tokens", msg.totalTokens());
            m.put("created_at", msg.createdAt().toString());
            messages.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("session", sessionPayload(row));
        resp.put("messages", messages);
        return resp;
    }

    /**
     * 活跃轮次事件流 SSE：Last-Event-ID 游标续传（新连接 0 从头回放）；15s 心跳；
     * 终态（done/error）补发后收流。运行时缺席（重启/过期）→ 终端 error 事件
     * （历史经 GET /sessions/{id} 回看）。
     */
    @GetMapping(value = "/sessions/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String id,
                             @RequestHeader(value = "Last-Event-ID", required = false)
                             String lastEventId) {
        long userId = users.currentUserId();
        sessions.requireOwned(userId, id);
        ResearchSessionRegistry.SessionEvents buffer = sessions.events(id);
        long cursor = parseCursor(lastEventId);
        SseEmitter emitter = new SseEmitter(0L);
        if (buffer == null) {
            ResearchTspControllerPump.sendAndComplete(emitter, "error", Map.of(
                    "message", SafeEcho.sanitize("会话运行时不可用（服务重启或已过期），历史请回看会话详情"),
                    "turn", 0));
            return emitter;
        }
        ResearchTspControllerPump.pump(emitter, buffer, cursor);
        return emitter;
    }

    // ─────────────────────────────────────────────── 小件

    private static Map<String, Object> sessionPayload(AgentSessionRepository.AgentSessionRow row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.id());
        m.put("title", row.title());
        m.put("key_source", row.keySource());
        m.put("role_id", row.roleId());
        m.put("created_at", row.createdAt().toString());
        m.put("updated_at", row.updatedAt().toString());
        return m;
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static long parseCursor(String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(lastEventId.trim()));
        } catch (NumberFormatException e) {
            throw new BizException(AgentErrors.PARAM_INVALID, "Last-Event-ID 须为非负整数");
        }
    }

    /** SSE 泵（静态内聚类，mining events 泵同款：轮询缓冲 + 心跳 + 终态必达）。 */
    private static final class ResearchTspControllerPump {

        static void pump(SseEmitter emitter, ResearchSessionRegistry.SessionEvents buffer,
                         long cursor) {
            Thread.ofVirtual().name("research-sse-pump-", 0).start(() -> {
                long localCursor = cursor;
                long lastSend = System.currentTimeMillis();
                boolean terminalSent = false;
                try {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().comment("connected").reconnectTime(3000));
                    }
                    while (true) {
                        for (ResearchSessionRegistry.SessionEvent event : buffer.from(localCursor)) {
                            localCursor = event.id();
                            if ("done".equals(event.name()) || "error".equals(event.name())) {
                                terminalSent = true;
                            }
                            send(emitter, event.name(), event.payload());
                            lastSend = System.currentTimeMillis();
                        }
                        if (buffer.terminal()) {
                            if (!terminalSent) {
                                // 游标已越过终端事件的补发（终态收流必达客户端）
                                send(emitter, "done", Map.of("replayed", true));
                            }
                            synchronized (emitter) {
                                emitter.complete();
                            }
                            return;
                        }
                        if (System.currentTimeMillis() - lastSend >= SSE_HEARTBEAT_MILLIS) {
                            synchronized (emitter) {
                                emitter.send(SseEmitter.event().comment("heartbeat"));
                            }
                            lastSend = System.currentTimeMillis();
                        }
                        TimeUnit.MILLISECONDS.sleep(SSE_POLL_MILLIS);
                    }
                } catch (Exception e) {
                    emitter.completeWithError(e);
                }
            });
        }

        static void sendAndComplete(SseEmitter emitter, String name, Map<String, Object> payload) {
            Thread.ofVirtual().name("research-sse-once-", 0).start(() -> {
                try {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().name(name)
                                .data(payload, MediaType.APPLICATION_JSON));
                        emitter.complete();
                    }
                } catch (Exception e) {
                    emitter.completeWithError(e);
                }
            });
        }

        private static void send(SseEmitter emitter, String name, Map<String, Object> payload) {
            try {
                synchronized (emitter) {
                    emitter.send(SseEmitter.event().name(name)
                            .data(payload, MediaType.APPLICATION_JSON));
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }
}
