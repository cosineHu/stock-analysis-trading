package com.cosine.stock.app.ai.research;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.AgentErrors;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.storage.agent.AgentMessageRepository;
import com.cosine.stock.infrastructure.storage.agent.AgentSessionRepository;
import com.cosine.stock.infrastructure.storage.llm.LlmUsageLogStore;
import com.cosine.stock.infrastructure.storage.llm.LlmUsageLogStore.UsageEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 研究会话编排（票 M6-04）：创建/续轮 → streamEvents → ①事件缓冲（SSE 回放面）
 * ②消息持久化（PG 单一事实源，spec Q7）③ModelCallEndEvent usage 聚合落
 * ai_usage_logs（spec Q9）。
 *
 * <p>轮次在虚拟线程异步执行（控制器立即返回 session_id，事件经 SSE 消费）；
 * 同会话同时最多一个活跃轮次（CAS 互斥，AGENT-STATE 拒绝并发发起）。
 * 历史回放 = PG 消息流（重启安全）；事件缓冲仅存活于进程内运行时，
 * 运行时缺席（重启/过期）时 SSE 端点如实返回终端 error 事件。
 */
@Service
public class ResearchSessionExe {

    private static final Logger log = LoggerFactory.getLogger(ResearchSessionExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单条用户消息长度护栏（§9.5 负载上界口径）。 */
    public static final int MAX_MESSAGE_CHARS = 8_000;
    /** 单工具调用参数快照上限（tool_calls jsonb 防爆）。 */
    static final int MAX_TOOL_ARGS_CHARS = 2_000;

    private final AgentSessionRepository sessions;
    private final AgentMessageRepository messages;
    private final ResearchSessionRegistry registry;
    private final ResearchAgentFactory factory;
    private final LlmUsageLogStore usageLogs;
    private final com.cosine.stock.app.user.executor.UserContextResolver users;
    private final String modelName;
    private final ExecutorService turnExecutor;

    public ResearchSessionExe(AgentSessionRepository sessions,
                              AgentMessageRepository messages,
                              ResearchSessionRegistry registry,
                              ResearchAgentFactory factory,
                              LlmUsageLogStore usageLogs,
                              com.cosine.stock.app.user.executor.UserContextResolver users,
                              @Value("${AI_MODEL_NAME:unknown}") String modelName) {
        this.sessions = sessions;
        this.messages = messages;
        this.registry = registry;
        this.factory = factory;
        this.usageLogs = usageLogs;
        this.users = users;
        this.modelName = modelName;
        this.turnExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("research-turn-", 0).factory());
    }

    /**
     * 发起产物：session_id + fuyao 密钥来源（前端「系统通道」徽标数据面）
     * + 会话投研角色（票 M8-04，恒为归一后的合法 id）+ 轮次。
     */
    public record SessionStarted(String sessionId, String keySource, String roleId, int turn) {
    }

    /** 创建会话并发起第一轮（roleId 可选缺省 neutral；未知 id → AGENT-001）。 */
    public SessionStarted create(String message, String title, String roleId) {
        String text = requireMessage(message);
        // 角色校验先于 LLM 配置检查（AGENT-001 先于 AGENT-LLM，参数错不吞引导语义）
        String role = requireRole(roleId);
        if (!factory.llmConfigured()) {
            throw new BizException(AgentErrors.ORCHESTRATION_FAILED,
                    "AI 未配置（AI_API_KEY/AI_BASE_URL/AI_MODEL_NAME），请在环境配置后重试");
        }
        long userId = users.currentUserId();
        String username = users.currentUsername();
        String sessionId = newSessionId();
        ResearchAgentFactory.Built built = factory.build(username, role);
        ResearchSessionRegistry.SessionRuntime runtime =
                new ResearchSessionRegistry.SessionRuntime(built.agent(), built.wrappers(),
                        built.keySource());
        registry.putIfAbsent(sessionId, runtime);
        sessions.insert(sessionId, userId, normalizeTitle(title, text), built.keySource(), role);
        messages.insert(sessionId, 1, "user", text, null, null, null, null);
        startTurn(new TurnSession(sessionId, username, userId, runtime, 1));
        return new SessionStarted(sessionId, built.keySource(), role, 1);
    }

    /**
     * 既有会话追加一轮（历史回放自 PG，重启后运行时按需重建）。roleId 可选：
     * 缺省沿用会话既有角色（历史 NULL 行归 neutral）；显式传入且与既有不同时
     * 落库换角色——对已活跃运行时不热替换 agent，新 prompt 自下次运行时重建起生效。
     */
    public SessionStarted continueTurn(String sessionId, String message, String roleId) {
        String text = requireMessage(message);
        long userId = users.currentUserId();
        String username = users.currentUsername();
        AgentSessionRepository.AgentSessionRow row = requireOwned(userId, sessionId);
        String storedRole = row.roleId() == null ? ResearchRoles.NEUTRAL : row.roleId();
        String role = roleId == null || roleId.isBlank() ? storedRole : requireRole(roleId);
        if (!role.equals(row.roleId())) {
            sessions.updateRole(sessionId, role);
        }
        registry.sweepExpired();
        ResearchSessionRegistry.SessionRuntime runtime = registry.get(sessionId);
        if (runtime == null) {
            ResearchAgentFactory.Built built = factory.build(username, role);
            runtime = new ResearchSessionRegistry.SessionRuntime(built.agent(), built.wrappers(),
                    built.keySource());
            runtime = registry.putIfAbsent(sessionId, runtime);
        }
        int turn = messages.maxTurn(sessionId) + 1;
        messages.insert(sessionId, turn, "user", text, null, null, null, null);
        sessions.touch(sessionId);
        startTurn(new TurnSession(sessionId, username, userId, runtime, turn));
        return new SessionStarted(sessionId, runtime.keySource(), role, turn);
    }

    /** 会话摘要视图（架构巡检 C3 治理：web 层不再感知会话仓储行类型）。 */
    public record SessionSummary(String id, String title, String keySource, String roleId,
                                 String createdAt, String updatedAt) {
    }

    /** 消息视图（toolCalls 已转 plain Object——Jackson2 JsonNode 直传会被 Jackson3
     *  序列化为元数据垃圾，M5 投影同款坑；转换收编进本层）。 */
    public record MessageView(long id, int turn, String role, String content, Object toolCalls,
                              Integer promptTokens, Integer completionTokens, Integer totalTokens,
                              String createdAt) {
    }

    /** 历史回放面（会话摘要 + 消息视图）。 */
    public record SessionDetail(SessionSummary session, List<MessageView> messages) {
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper TOOL_CALLS_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 当前用户会话列表（新→旧，limit 钳制 [1,100]）。 */
    public List<SessionSummary> listSummaries(long userId, int limit) {
        return listMine(userId, limit).stream().map(ResearchSessionExe::toSummary).toList();
    }

    /** 历史回放面（归属校验 + 消息视图，tokens 随行）。 */
    public SessionDetail detail(long userId, String sessionId) {
        AgentSessionRepository.AgentSessionRow row = requireOwned(userId, sessionId);
        List<MessageView> messages = history(sessionId).stream().map(msg -> new MessageView(
                msg.id(), msg.turn(), msg.role(), msg.content(),
                toToolCalls(msg.toolCalls()),
                msg.promptTokens(), msg.completionTokens(), msg.totalTokens(),
                msg.createdAt().toString())).toList();
        return new SessionDetail(toSummary(row), messages);
    }

    /** 归属断言（SSE 面只需谓词语义，不消费行）。 */
    public void assertOwned(long userId, String sessionId) {
        requireOwned(userId, sessionId);
    }

    private static Object toToolCalls(com.fasterxml.jackson.databind.JsonNode node) {
        return node == null ? null : TOOL_CALLS_JSON.convertValue(node, Object.class);
    }

    static SessionSummary toSummary(AgentSessionRepository.AgentSessionRow row) {
        return new SessionSummary(row.id(), row.title(), row.keySource(), row.roleId(),
                row.createdAt().toString(), row.updatedAt().toString());
    }

    /** 会话归属谓词：跨用户/不存在同 AGENT-NF 404（不泄露存在性，mining 同款）。 */
    public AgentSessionRepository.AgentSessionRow requireOwned(long userId, String sessionId) {
        return sessions.findById(sessionId)
                .filter(r -> r.userId() == userId)
                .orElseThrow(() -> new BizException(AgentErrors.SESSION_NOT_FOUND,
                        "会话不存在: " + SafeEcho.sanitize(sessionId)));
    }

    public List<AgentSessionRepository.AgentSessionRow> listMine(long userId, int limit) {
        return sessions.findByUser(userId, Math.min(Math.max(limit, 1), 100));
    }

    public List<AgentMessageRepository.AgentMessageRow> history(String sessionId) {
        return messages.findBySession(sessionId);
    }

    /** 活跃轮次事件缓冲；运行时缺席（重启/过期）→ null。 */
    public ResearchSessionRegistry.SessionEvents events(String sessionId) {
        ResearchSessionRegistry.SessionRuntime runtime = registry.get(sessionId);
        return runtime == null ? null : runtime.events();
    }

    // ─────────────────────────────────────────────── 轮次执行

    private void startTurn(TurnSession ts) {
        if (!ts.runtime().turnRunning.compareAndSet(false, true)) {
            throw new BizException(AgentErrors.SESSION_STATE_INVALID, "会话有进行中的轮次，请稍后再发起");
        }
        turnExecutor.execute(() -> doTurn(ts));
    }

    /** 轮次主体（虚拟线程）：streamEvents → 事件缓冲 + usage 聚合 + 助手消息落库。 */
    private void doTurn(TurnSession ts) {
        long t0 = System.currentTimeMillis();
        TurnCollector collector = new TurnCollector(ts);
        try {
            List<Msg> history = new ArrayList<>();
            for (AgentMessageRepository.AgentMessageRow row : messages.findBySession(ts.sessionId())) {
                history.add(Msg.builder()
                        .role("user".equals(row.role()) ? MsgRole.USER : MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text(row.content()).build())
                        .build());
            }
            RuntimeContext ctx = RuntimeContext.builder()
                    .userId(ts.username())
                    .sessionId(ts.sessionId())
                    .build();
            ((ReActAgent) ts.runtime().agent).streamEvents(history, ctx)
                    .doOnNext(collector::onEvent)
                    .blockLast();
            finishTurn(ts, collector, System.currentTimeMillis() - t0);
        } catch (Throwable e) {
            log.warn("research turn failed: session={} err={}", ts.sessionId(), e.toString());
            String reason = SafeEcho.sanitize(String.valueOf(e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage()));
            try {
                messages.insert(ts.sessionId(), ts.turn(), "assistant",
                        "（本轮生成失败：" + reason + "）",
                        collector.toolCallsJson(), collector.promptTokens,
                        collector.completionTokens, collector.totalTokens);
            } catch (RuntimeException persistError) {
                log.warn("research turn failure persist ignored: {}", persistError.toString());
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("message", reason);
            payload.put("turn", ts.turn());
            ts.runtime().events().append("error", payload);
        } finally {
            ts.runtime().turnRunning.set(false);
        }
    }

    private void finishTurn(TurnSession ts, TurnCollector collector, long elapsedMs) {
        String answer = collector.finalText();
        messages.insert(ts.sessionId(), ts.turn(), "assistant", answer, collector.toolCallsJson(),
                collector.promptTokens, collector.completionTokens, collector.totalTokens);
        if (collector.totalTokens > 0 || collector.promptTokens > 0 || collector.completionTokens > 0) {
            try {
                // 虚拟线程无 SecurityContext——属主 userId 由发起时固化在 TurnSession
                usageLogs.record(new UsageEntry(ts.ownerUserId(), "openai", modelName,
                        "research", collector.promptTokens, collector.completionTokens,
                        collector.totalTokens, elapsedMs));
            } catch (RuntimeException e) {
                log.warn("research usage log ignored: {}", SafeEcho.sanitize(e.toString()));
            }
        }
        sessions.touch(ts.sessionId());
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("turn", ts.turn());
        done.put("prompt_tokens", collector.promptTokens);
        done.put("completion_tokens", collector.completionTokens);
        done.put("total_tokens", collector.totalTokens);
        ts.runtime().events().append("done", done);
    }

    /** 一轮的绑定上下文（虚拟线程携带，免 thread-local 传递；属主 userId 固化供 usage 落库）。 */
    private record TurnSession(String sessionId, String username, long ownerUserId,
                               ResearchSessionRegistry.SessionRuntime runtime, int turn) {
    }

    /** 轮次事件收集器：增量透传缓冲 + 最终文本/工具轨迹/usage 聚合。 */
    private final class TurnCollector {
        private final TurnSession ts;
        private final StringBuilder text = new StringBuilder();
        private final Map<String, Map<String, Object>> toolCalls = new LinkedHashMap<>();
        private final Map<String, StringBuilder> toolArgs = new ConcurrentHashMap<>();
        private final AtomicBoolean textStarted = new AtomicBoolean(false);
        private String resultText;
        int promptTokens;
        int completionTokens;
        int totalTokens;

        TurnCollector(TurnSession ts) {
            this.ts = ts;
        }

        void onEvent(AgentEvent event) {
            ResearchSessionRegistry.SessionEvents buffer = ts.runtime().events();
            if (event instanceof TextBlockStartEvent) {
                if (textStarted.compareAndSet(false, true)) {
                    buffer.append("text_start", Map.of());
                }
            } else if (event instanceof TextBlockDeltaEvent delta) {
                text.append(delta.getDelta());
                buffer.append("text_delta", Map.of("delta", delta.getDelta()));
            } else if (event instanceof ThinkingBlockDeltaEvent thinking) {
                buffer.append("thinking_delta", Map.of("delta", thinking.getDelta()));
            } else if (event instanceof ToolCallStartEvent call) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("id", call.getToolCallId());
                payload.put("name", call.getToolCallName());
                buffer.append("tool_call", payload);
                toolCalls.put(call.getToolCallId(), new LinkedHashMap<>(payload));
            } else if (event instanceof ToolCallDeltaEvent args) {
                StringBuilder sb = toolArgs.computeIfAbsent(args.getToolCallId(),
                        k -> new StringBuilder());
                if (sb.length() < MAX_TOOL_ARGS_CHARS) {
                    sb.append(args.getDelta());
                }
            } else if (event instanceof ToolResultTextDeltaEvent resultDelta) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("id", resultDelta.getToolCallId());
                payload.put("name", resultDelta.getToolCallName());
                payload.put("delta", resultDelta.getDelta());
                buffer.append("tool_result_delta", payload);
            } else if (event instanceof ToolResultEndEvent result) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("id", result.getToolCallId());
                payload.put("name", result.getToolCallName());
                payload.put("state", String.valueOf(result.getState()));
                buffer.append("tool_result", payload);
                Map<String, Object> record = toolCalls.get(result.getToolCallId());
                if (record != null) {
                    record.put("state", String.valueOf(result.getState()));
                    StringBuilder args = toolArgs.get(result.getToolCallId());
                    if (args != null && !args.isEmpty()) {
                        record.put("args", truncateArgs(args.toString()));
                    }
                }
            } else if (event instanceof ModelCallEndEvent modelEnd) {
                ChatUsage usage = modelEnd.getUsage();
                if (usage != null) {
                    promptTokens += orZero(usage.getInputTokens());
                    completionTokens += orZero(usage.getOutputTokens());
                    totalTokens += orZero(usage.getTotalTokens());
                }
            } else if (event instanceof RequireUserConfirmEvent confirm) {
                Map<String, Object> payload = new LinkedHashMap<>();
                List<Map<String, Object>> calls = new ArrayList<>();
                confirm.getToolCalls().forEach(toolUse -> calls.add(Map.of(
                        "id", String.valueOf(toolUse.getId()),
                        "name", String.valueOf(toolUse.getName()))));
                payload.put("tool_calls", calls);
                buffer.append("confirm_required", payload);
            } else if (event instanceof AgentResultEvent result) {
                resultText = textOf(result.getResult());
            }
            // AGENT_START/AGENT_END/其余块事件不透传（终态由 done/error 承载）
        }

        String finalText() {
            if (resultText != null && !resultText.isBlank()) {
                return resultText;
            }
            return text.isEmpty() ? "（无文本产出）" : text.toString();
        }

        JsonNode toolCallsJson() {
            if (toolCalls.isEmpty()) {
                return null;
            }
            return JSON.valueToTree(List.copyOf(toolCalls.values()));
        }

        private static String truncateArgs(String args) {
            return args.length() <= MAX_TOOL_ARGS_CHARS ? args
                    : args.substring(0, MAX_TOOL_ARGS_CHARS) + "...[截断]";
        }
    }

    // ─────────────────────────────────────────────── 小件

    private static String textOf(Msg msg) {
        if (msg == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : msg.getContent()) {
            if (block instanceof TextBlock textBlock) {
                sb.append(textBlock.getText());
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static int orZero(Integer v) {
        return v == null ? 0 : v;
    }

    private String requireMessage(String message) {
        if (message == null || message.isBlank()) {
            throw new BizException(AgentErrors.PARAM_INVALID, "message 不能为空");
        }
        if (message.length() > MAX_MESSAGE_CHARS) {
            throw new BizException(AgentErrors.PARAM_INVALID,
                    "message 最长 " + MAX_MESSAGE_CHARS + " 字符");
        }
        return message.strip();
    }

    /**
     * 角色归一（票 M8-04）：缺省/空白 → neutral；未知 id → AGENT-001
     * （sysPromptOf 的 IllegalArgumentException 在此转为参数错误信封）。
     */
    private static String requireRole(String roleId) {
        if (roleId == null || roleId.isBlank()) {
            return ResearchRoles.NEUTRAL;
        }
        String id = roleId.strip();
        if (!ResearchRoles.exists(id)) {
            throw new BizException(AgentErrors.PARAM_INVALID, "未知角色: " + id);
        }
        return id;
    }

    private static String normalizeTitle(String title, String firstMessage) {
        if (title != null && !title.isBlank()) {
            return title.strip();
        }
        String base = firstMessage.replace('\n', ' ');
        return base.length() <= 40 ? base : base.substring(0, 40) + "…";
    }

    private static String newSessionId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }
}
