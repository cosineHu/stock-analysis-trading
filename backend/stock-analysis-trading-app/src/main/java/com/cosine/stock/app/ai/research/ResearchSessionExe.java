package com.cosine.stock.app.ai.research;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.UserContextResolver;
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
import io.agentscope.core.event.ConfirmResult;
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
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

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
    private final UserContextResolver users;
    private final String modelName;
    private final ExecutorService turnExecutor;

    public ResearchSessionExe(AgentSessionRepository sessions,
                              AgentMessageRepository messages,
                              ResearchSessionRegistry registry,
                              ResearchAgentFactory factory,
                              LlmUsageLogStore usageLogs,
                              UserContextResolver users,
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
        startTurn(new TurnSession(sessionId, username, userId, runtime, 1, null));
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
        startTurn(new TurnSession(sessionId, username, userId, runtime, turn, null));
        return new SessionStarted(sessionId, runtime.keySource(), role, turn);
    }

    /**
     * HITL 确认回传（checkpoint §十九，撤 M6 偏差 §E 的空载声明）：按 replyId 原子
     * 取走挂起确认并发起续轮——续轮输入把 reply-id 元数据与挂起的 ToolUseBlocks
     * 回放到最后一条 assistant 消息上（agentscope 校验语义：无 stateStore 时传入
     * history 即记忆），决策以 {@link ConfirmResult} 元数据随续轮入列，agent 据此
     * 执行已批准调用 / 拒绝未批准调用。
     *
     * <p>未知会话 / 运行时缺席（重启、TTL 过期）/ replyId 不匹配 → AGENT-NF 404
     * （assistant 确认卡同语义：不存在或已过期）；并发轮次经 startTurn CAS →
     * AGENT-STATE 400。角色沿用会话既有（本端点不改角色）。
     */
    public SessionStarted confirmAndResume(String sessionId, String replyId, boolean approve) {
        long userId = users.currentUserId();
        String username = users.currentUsername();
        AgentSessionRepository.AgentSessionRow row = requireOwned(userId, sessionId);
        registry.sweepExpired();
        ResearchSessionRegistry.SessionRuntime runtime = registry.get(sessionId);
        if (runtime == null) {
            throw new BizException(AgentErrors.SESSION_NOT_FOUND,
                    "确认请求不存在或已过期（会话运行时不可用）");
        }
        ResearchSessionRegistry.SessionRuntime.PendingConfirm pending =
                runtime.takePendingConfirm(replyId);
        if (pending == null) {
            throw new BizException(AgentErrors.SESSION_NOT_FOUND, "确认请求不存在或已过期");
        }
        int turn = messages.maxTurn(sessionId) + 1;
        sessions.touch(sessionId);
        startTurn(new TurnSession(sessionId, username, userId, runtime, turn,
                new ResumeConfirm(pending.replyId(), pending.toolCalls(), approve)));
        String role = row.roleId() == null ? ResearchRoles.NEUTRAL : row.roleId();
        return new SessionStarted(sessionId, runtime.keySource(), role, turn);
    }

    /**
     * 续轮历史回放：把 reply-id 元数据与挂起 ToolUseBlocks 装回最后一条 assistant
     * 消息（PG 重建的历史只有 TextBlock），决策结果以 {@link ConfirmResult} 元数据
     * 附在一条补充 user 消息上。agentscope 无 stateStore 时每次调用以传入 history
     * 为记忆——校验（resolvePendingConfirmRequestReplyId / extractAndValidateConfirmResults）
     * 全部落在回放后的消息上。
     */
    private static void applyResume(List<Msg> history, ResumeConfirm resume) {
        int last = -1;
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i).getRole() == MsgRole.ASSISTANT) {
                last = i;
                break;
            }
        }
        if (last < 0) {
            // 无 assistant 消息（不该发生：confirm 必在 assistant 发起工具后）——原样放行，
            // 让 agentscope 校验给出真实错误而非本地猜测
            history.add(Msg.builder().role(MsgRole.USER)
                    .textContent(resume.approved() ? "（用户已确认执行）" : "（用户已拒绝）")
                    .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS,
                            buildConfirmResults(resume)))
                    .build());
            return;
        }
        Msg base = history.get(last);
        String text = base.getTextContent();
        List<ContentBlock> blocks = new ArrayList<>();
        if (text != null && !text.isBlank()) {
            blocks.add(TextBlock.builder().text(text).build());
        }
        blocks.addAll(resume.toolCalls());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(Msg.METADATA_CONFIRM_REQUEST_REPLY_ID, resume.replyId());
        history.set(last, base.withContent(blocks).withMetadata(meta));
        history.add(Msg.builder().role(MsgRole.USER)
                .textContent(resume.approved()
                        ? "（用户已确认执行挂起的工具调用）"
                        : "（用户拒绝了挂起的工具调用）")
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, buildConfirmResults(resume)))
                .build());
    }

    private static List<ConfirmResult> buildConfirmResults(ResumeConfirm resume) {
        List<ConfirmResult> results = new ArrayList<>();
        for (ToolUseBlock call : resume.toolCalls()) {
            results.add(new ConfirmResult(resume.approved(), call));
        }
        return results;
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

    /**
     * 挂起确认投影（detail 面恢复 HITL 决策入口，补记七十九）：confirm_required 是
     * SSE 事件不落库——刷新/断线后前端无从得知有决策挂起，只剩「（无文本产出）」
     * 的空轮。从进程内注册表<b>如实</b>投影：运行时缺席（重启/TTL 过期）或无挂起
     * 或已被取走（=已裁决）→ null。
     */
    public record PendingConfirmView(String replyId, List<Map<String, Object>> toolCalls) {
    }

    /** 只读查看当前挂起确认（不取走——取走仅在决策端点，语义见
     * {@link ResearchSessionRegistry.SessionRuntime#peekPendingConfirm}）。 */
    public PendingConfirmView pendingConfirm(long userId, String sessionId) {
        requireOwned(userId, sessionId);
        ResearchSessionRegistry.SessionRuntime runtime = registry.get(sessionId);
        if (runtime == null) {
            return null;
        }
        ResearchSessionRegistry.SessionRuntime.PendingConfirm pending = runtime.peekPendingConfirm();
        if (pending == null) {
            return null;
        }
        List<Map<String, Object>> calls = new ArrayList<>();
        for (ToolUseBlock toolUse : pending.toolCalls()) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("id", toolUse.getId());
            c.put("name", toolUse.getName());
            String args = argsJson(toolUse.getInput());
            c.put("args", args.length() <= MAX_TOOL_ARGS_CHARS ? args
                    : args.substring(0, MAX_TOOL_ARGS_CHARS) + "...[截断]");
            calls.add(c);
        }
        return new PendingConfirmView(pending.replyId(), calls);
    }

    private static final ObjectMapper TOOL_CALLS_JSON =
            new ObjectMapper();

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

    private static Object toToolCalls(JsonNode node) {
        return node == null ? null : TOOL_CALLS_JSON.convertValue(node, Object.class);
    }

    /** ToolUseBlock 入参 Map → JSON 文本（轨迹落库口径与 ToolCallDelta 累积一致）；失败退 toString。 */
    private static String argsJson(Map<String, Object> input) {
        try {
            return TOOL_CALLS_JSON.writeValueAsString(input == null ? Map.of() : input);
        } catch (Exception e) {
            return String.valueOf(input);
        }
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
        // Session cursor/history stays monotonic across turns; only the terminal state is per-turn.
        ts.runtime().events().beginTurn();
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
            if (ts.resume() != null) {
                applyResume(history, ts.resume());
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
                               ResearchSessionRegistry.SessionRuntime runtime, int turn,
                               ResumeConfirm resume) {
    }

    /**
     * HITL 确认回传续轮载荷（checkpoint §十九）：replyId 与挂起的 ToolUseBlocks
     * 来自注册表 PendingConfirm（同一批对象——agentscope 校验按对象 id 匹配），
     * approve 为整卡裁决（前端确认卡单对按钮）。
     */
    private record ResumeConfirm(String replyId, List<ToolUseBlock> toolCalls, boolean approved) {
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
                payload.put("reply_id", confirm.getReplyId());
                payload.put("tool_calls", calls);
                buffer.append("confirm_required", payload);
                // 登记挂起确认（HITL 回传面）：ToolUseBlock 原对象留存——续轮校验按
                // 对象匹配；同时补齐 toolCalls 轨迹，保证 assistant 行落库含挂起调用
                ts.runtime().setPendingConfirm(
                        new ResearchSessionRegistry.SessionRuntime.PendingConfirm(
                        confirm.getReplyId(), List.copyOf(confirm.getToolCalls()),
                        System.currentTimeMillis()));
                for (ToolUseBlock toolUse : confirm.getToolCalls()) {
                    toolCalls.computeIfAbsent(toolUse.getId(), k -> {
                        Map<String, Object> record = new LinkedHashMap<>();
                        record.put("id", toolUse.getId());
                        record.put("name", toolUse.getName());
                        record.put("args", truncateArgs(argsJson(toolUse.getInput())));
                        return record;
                    });
                }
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
