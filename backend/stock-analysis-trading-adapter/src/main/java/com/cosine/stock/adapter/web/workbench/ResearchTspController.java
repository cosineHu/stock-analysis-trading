package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.AgentErrors;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.app.ai.research.ResearchSessionExe;
import com.cosine.stock.app.ai.research.ResearchSessionRegistry;
import com.cosine.stock.adapter.web.realtime.SseBufferPump;
import com.cosine.stock.app.user.executor.UserContextResolver;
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

    /**
     * HITL 确认回传（checkpoint §十九）：{reply_id, approve} → 续轮发起
     * {ok, id, turn}。新轮事件沿同一 SSE 缓冲追加（前端决策后以新 turn 重开流）。
     * 未知会话 / 运行时缺席 / replyId 不匹配 → 404 AGENT-NF（assistant 确认卡同
     * 语义）；并发轮次 → 400 AGENT-STATE。
     */
    @PostMapping("/sessions/{id}/confirm")
    public Map<String, Object> confirm(@PathVariable String id,
                                       @RequestBody Map<String, Object> body) {
        String replyId = str(body.get("reply_id"));
        if (replyId == null || replyId.isBlank()) {
            throw new BizException(AgentErrors.PARAM_INVALID, "reply_id 必填");
        }
        boolean approve = Boolean.TRUE.equals(body.get("approve"));
        ResearchSessionExe.SessionStarted started = sessions.confirmAndResume(id, replyId, approve);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("id", started.sessionId());
        resp.put("role_id", started.roleId());
        resp.put("turn", started.turn());
        return resp;
    }

    /** 当前用户会话列表（新→旧）：{items:[...], total}。 */
    @GetMapping("/sessions")
    public Map<String, Object> list(@RequestParam(defaultValue = "20") int limit) {
        long userId = users.currentUserId();
        List<ResearchSessionExe.SessionSummary> rows = sessions.listSummaries(userId, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        for (ResearchSessionExe.SessionSummary row : rows) {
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
        ResearchSessionExe.SessionDetail detail = sessions.detail(userId, id);
        List<Map<String, Object>> messages = new ArrayList<>();
        for (ResearchSessionExe.MessageView msg : detail.messages()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", msg.id());
            m.put("turn", msg.turn());
            m.put("role", msg.role());
            m.put("content", msg.content());
            m.put("tool_calls", msg.toolCalls());
            m.put("prompt_tokens", msg.promptTokens());
            m.put("completion_tokens", msg.completionTokens());
            m.put("total_tokens", msg.totalTokens());
            m.put("created_at", msg.createdAt());
            messages.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("session", sessionPayload(detail.session()));
        resp.put("messages", messages);
        // 挂起确认（HITL 决策入口恢复，补记七十九）：confirm_required 是 SSE 事件
        // 不落库，刷新后前端靠这里如实重建决策横幅；无挂起/运行时缺席 → null
        ResearchSessionExe.PendingConfirmView pending = sessions.pendingConfirm(userId, id);
        resp.put("pending_confirm", pending == null ? null : Map.of(
                "reply_id", String.valueOf(pending.replyId()),
                "tool_calls", pending.toolCalls()));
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
        sessions.assertOwned(userId, id);
        ResearchSessionRegistry.SessionEvents buffer = sessions.events(id);
        long cursor = parseCursor(lastEventId);
        SseEmitter emitter = new SseEmitter(0L);
        if (buffer == null) {
            SseBufferPump.sendOnceAndComplete(emitter, "research-sse-once-", "error", Map.of(
                    "message", SafeEcho.sanitize("会话运行时不可用（服务重启或已过期），历史请回看会话详情"),
                    "turn", 0));
            return emitter;
        }
        SseBufferPump.pump(emitter, "research-sse-pump-", cursor,
                SSE_POLL_MILLIS, SSE_HEARTBEAT_MILLIS, new SseBufferPump.Buffer() {
                    @Override
                    public List<SseBufferPump.Frame> from(long cursor) {
                        return buffer.from(cursor).stream()
                                .map(e -> new SseBufferPump.Frame(e.id(), e.name(), e.payload()))
                                .toList();
                    }

                    @Override
                    public boolean terminal() {
                        return buffer.terminal();
                    }

                    @Override
                    public SseBufferPump.Frame terminalReplay() {
                        // 游标越过终端事件的补发（终态收流必达客户端）
                        return new SseBufferPump.Frame(0, "done", Map.of("replayed", true));
                    }

                    @Override
                    public boolean isTerminalName(String name) {
                        return "done".equals(name) || "error".equals(name);
                    }
                });
        return emitter;
    }

    // ─────────────────────────────────────────────── 小件

    private static Map<String, Object> sessionPayload(ResearchSessionExe.SessionSummary row) {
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

}
