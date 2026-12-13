package com.cosine.stock.app.ai.research;

import com.cosine.stock.client.util.SafeEcho;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.mcp.McpClientWrapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 研究会话运行时注册表（票 M6-04）：sessionId → 进程内运行时（ReActAgent +
 * fuyao MCP wrappers + 事件环形缓冲）。spec Q7——会话<b>产物</b>持久化在 PG
 * （agent_sessions/agent_messages 单一事实源），本表只承载<b>活跃轮次</b>的
 * agent 实例与事件流；进程重启/表项过期后运行时按需重建（历史回放走 PG）。
 *
 * <p>事件缓冲即 SSE 回放面：Last-Event-ID 游标续传（mining 注册表同款语义），
 * 终态事件留存供断线补发。惰性过期清扫（无后台线程；表项轻量，会话规模小）。
 */
@Component
public class ResearchSessionRegistry {

    private static final Logger log = LoggerFactory.getLogger(ResearchSessionRegistry.class);

    /** 运行时缓存 TTL（无新轮次访问超此时长即惰性清除并 close MCP 连接）。 */
    public static final long TTL_MILLIS = 30 * 60_000L;

    /** 单条会话事件（SSE 载体；id 即 Last-Event-ID 游标）。 */
    public record SessionEvent(long id, String name, Map<String, Object> payload) {
    }

    /** 会话事件环形缓冲（同步守护；终态后只读供回放）。 */
    public static final class SessionEvents {
        private final List<SessionEvent> events = new ArrayList<>();
        private boolean terminal;
        private SessionEvent terminalEvent;

        /** Start a new logical turn while preserving the session-wide event cursor/history. */
        public synchronized void beginTurn() {
            terminal = false;
            terminalEvent = null;
        }

        public synchronized long append(String name, Map<String, Object> payload) {
            SessionEvent event = new SessionEvent(events.size() + 1, name,
                    payload == null ? Map.of() : payload);
            events.add(event);
            if (isTerminalName(name)) {
                terminal = true;
                terminalEvent = event;
            }
            return event.id();
        }

        /** 游标之后的事件（新连接传 0 从头回放）。 */
        public synchronized List<SessionEvent> from(long cursor) {
            if (cursor >= events.size()) {
                return List.of();
            }
            return List.copyOf(events.subList((int) cursor, events.size()));
        }

        public synchronized boolean terminal() {
            return terminal;
        }

        public synchronized int size() {
            return events.size();
        }

        public synchronized SessionEvent terminalEvent() {
            return terminalEvent;
        }

        static boolean isTerminalName(String name) {
            return "done".equals(name) || "error".equals(name);
        }
    }

    /** 会话运行时（agent + MCP 连接 + 事件缓冲 + 轮次互斥位）。 */
    public static final class SessionRuntime {
        final ReActAgent agent;
        final List<McpClientWrapper> wrappers;
        final String keySource;
        final SessionEvents events = new SessionEvents();
        final AtomicBoolean turnRunning = new AtomicBoolean(false);
        volatile long lastUsedAt = System.currentTimeMillis();

        /**
         * 待人工确认的挂起动作（HITL 确认回传，checkpoint §十九）：RequireUserConfirmEvent
         * 发出时登记，决策端点按 replyId 原子取走。随运行时 TTL 一同过期（决策迟了
         * 即如实 404——agentscope 侧 pending id 亦随运行时消失，语义一致）。
         */
        public record PendingConfirm(String replyId, List<ToolUseBlock> toolCalls, long createdAt) {
        }

        volatile PendingConfirm pendingConfirm;

        public SessionRuntime(ReActAgent agent,
                              List<McpClientWrapper> wrappers, String keySource) {
            this.agent = agent;
            this.wrappers = wrappers;
            this.keySource = keySource;
        }

        public SessionEvents events() {
            return events;
        }

        public String keySource() {
            return keySource;
        }

        public void setPendingConfirm(PendingConfirm pending) {
            this.pendingConfirm = pending;
        }

        /** 只读查看挂起确认（不取走——取走仅在决策端点 confirmAndResume，取走=已裁决）。 */
        public synchronized PendingConfirm peekPendingConfirm() {
            return pendingConfirm;
        }

        /** 按 replyId 原子取走挂起确认（不存在 / replyId 不匹配 → null，调用方如实 404）。 */
        public synchronized PendingConfirm takePendingConfirm(String replyId) {
            PendingConfirm p = pendingConfirm;
            if (p == null || !p.replyId().equals(replyId)) {
                return null;
            }
            pendingConfirm = null;
            return p;
        }
    }

    private final ConcurrentHashMap<String, SessionRuntime> runtimes = new ConcurrentHashMap<>();

    public SessionRuntime get(String sessionId) {
        SessionRuntime rt = runtimes.get(sessionId);
        if (rt != null) {
            rt.lastUsedAt = System.currentTimeMillis();
        }
        return rt;
    }

    /** 放置运行时；同 id 已有活跃运行时则原样返回既有（重建竞态防御）。 */
    public synchronized SessionRuntime putIfAbsent(String sessionId, SessionRuntime runtime) {
        SessionRuntime existing = runtimes.get(sessionId);
        if (existing != null) {
            existing.lastUsedAt = System.currentTimeMillis();
            return existing;
        }
        runtimes.put(sessionId, runtime);
        return runtime;
    }

    /** 会话终态清理（显式删除；MCP 连接兜底 close）。 */
    public void remove(String sessionId) {
        SessionRuntime rt = runtimes.remove(sessionId);
        closeQuietly(rt);
    }

    /** 惰性过期清扫：每次访问路径顺带执行（putIfAbsent/getOrSweep），无后台线程。 */
    public void sweepExpired() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, SessionRuntime> entry : runtimes.entrySet()) {
            SessionRuntime rt = entry.getValue();
            if (!rt.turnRunning.get() && now - rt.lastUsedAt > TTL_MILLIS
                    && runtimes.remove(entry.getKey(), rt)) {
                log.info("research session runtime expired: {}", entry.getKey());
                closeQuietly(rt);
            }
        }
    }

    private static void closeQuietly(SessionRuntime rt) {
        if (rt == null) {
            return;
        }
        for (McpClientWrapper wrapper : rt.wrappers) {
            try {
                wrapper.close();
            } catch (RuntimeException e) {
                log.debug("research session wrapper close ignored: {}",
                        SafeEcho.sanitize(String.valueOf(e)));
            }
        }
    }
}
