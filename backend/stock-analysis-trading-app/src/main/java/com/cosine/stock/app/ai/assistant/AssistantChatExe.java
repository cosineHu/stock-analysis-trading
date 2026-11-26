package com.cosine.stock.app.ai.assistant;

import com.cosine.stock.app.ai.AiStreamPump;
import com.cosine.stock.client.util.SafeEcho;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AI 助手对话编排（TSP {@code app/custom/assistant/chat_service.py} 对偶）：
 * 有界工具循环 + NDJSON 事件流。
 *
 * <p><b>为什么不用 {@code ReActAgent}</b>（本项目里它已用于 M6 研究 Agent）：
 * <ol>
 *   <li>它的事件是 31 类 UPPER_SNAKE（{@code TextBlockDeltaEvent} 等），而前端助手协议
 *       是 snake_case 的 {@code {type:delta,...}}——用它等于多一层映射，且中间状态不可控；</li>
 *   <li>确认闸门要「拒绝 / 超时 / 批准」三态分开回填给模型，而 agentscope 的
 *       {@code RequireUserConfirmEvent} 只给「确认/拒绝」两态，
 *       {@code PermissionGate} 是其 {@code CallExecution} 里的 private record，
 *       外部不可注入——定制不了这个语义。</li>
 * </ol>
 * 直接用 {@link Model#stream} 走循环，事件语义完全与前端口径对齐。
 *
 * <p><b>失败语义 fail-closed</b>：未配置或供应商协议失败时发 {@code error} 事件，
 * 不做纯文本降级（降级会让用户以为「AI 就是这样答的」，而实际是配置问题）。
 * 工具执行错误按契约回填给模型继续——模型可以换个工具或改口述。
 *
 * <p>事件通过 {@code sink} 逐条吐出，调用方负责写 wire（NDJSON 一行一条）。
 */
public class AssistantChatExe {

    private static final Logger log = LoggerFactory.getLogger(AssistantChatExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 保留的最近历史条数（约 8 轮对话）；更早截断以控 token。 */
    static final int MAX_HISTORY_MESSAGES = 16;
    /** 工具轮次检查点（非硬限）：到达后弹「是否继续」卡，继续则重置计数。 */
    static final int TOOL_ROUND_CHECKPOINT = 100;
    private static final Duration MODEL_CALL_TIMEOUT = Duration.ofSeconds(240);

    private final Model model;
    private final boolean modelConfigured;
    private final PendingActions pendingActions;
    private final int roundCheckpoint;

    public AssistantChatExe(Model model, boolean modelConfigured, PendingActions pendingActions) {
        this(model, modelConfigured, pendingActions, TOOL_ROUND_CHECKPOINT);
    }

    AssistantChatExe(Model model, boolean modelConfigured, PendingActions pendingActions,
                     int roundCheckpoint) {
        this.model = model;
        this.modelConfigured = modelConfigured;
        this.pendingActions = pendingActions;
        this.roundCheckpoint = roundCheckpoint;
    }

    /**
     * 执行一轮对话，逐条产出 NDJSON 事件（已序列化为带换行的行）。
     *
     * @param history     前端上行的历史消息（role/content/reasoning_*）
     * @param context     页面上下文（{@code page}/{@code symbol}），可 null
     * @param gateway     工具网关（已固化会话属主）
     * @param out         事件行消费者（调用方负责写与 flush）
     */
    public void chat(List<Map<String, Object>> history, Map<String, Object> context,
                     AssistantToolGateway gateway, Consumer<String> out) {
        if (!modelConfigured || model == null) {
            emit(out, AssistantEvents.error("no_key",
                    "AI 未配置：请先配置 AI_API_KEY / AI_BASE_URL / AI_MODEL_NAME 后重启。",
                    "/settings?tab=ai"));
            emit(out, AssistantEvents.done());
            return;
        }

        List<Map<String, Object>> truncated = truncateHistory(history);
        if (truncated.isEmpty()) {
            emit(out, AssistantEvents.error("model", "对话历史为空，请先输入问题。"));
            emit(out, AssistantEvents.done());
            return;
        }
        if (truncated.size() < history.size()) {
            emit(out, AssistantEvents.notice(
                    "对话较长，已仅保留最近 " + (MAX_HISTORY_MESSAGES / 2) + " 轮作为上下文。"));
        }

        List<Msg> messages = new ArrayList<>();
        messages.add(new SystemMessage(systemPrompt(context)));
        for (Map<String, Object> item : truncated) {
            messages.add(toMsg(item));
        }
        List<ToolSchema> schemas = AssistantToolCatalog.schemas();

        try {
            runLoop(messages, schemas, gateway, out);
        } catch (Exception e) {
            // 单轮失败收敛为 error 事件，不打断上游流（客户端已拿到前面的内容）
            Map<String, Object> error = classify(e);
            log.warn("assistant chat round failed: {}", SafeEcho.sanitize(String.valueOf(e.getMessage())));
            emit(out, error);
        } finally {
            emit(out, AssistantEvents.done());
        }
    }

    private void runLoop(List<Msg> messages, List<ToolSchema> schemas,
                         AssistantToolGateway gateway, Consumer<String> out) {
        int toolRounds = 0;
        boolean textSeen = false;
        while (true) {
            RoundOutcome round = callModel(messages, schemas, out);
            if (round.reasoning != null) {
                emit(out, AssistantEvents.assistantContext(round.reasoning, null));
            }
            if (round.text.length() > 0) {
                textSeen = true;
            }
            if (round.toolCalls.isEmpty()) {
                if (!textSeen) {
                    emit(out, AssistantEvents.error("model", "本轮未产出回答，请重试。"));
                }
                return;
            }

            toolRounds++;
            if (roundCheckpoint > 0 && toolRounds >= roundCheckpoint) {
                String checkpointId = newCallId();
                PendingActions.Pending action = pendingActions.register(
                        checkpointId, "rounds_continue", Map.of("reached", toolRounds));
                emit(out, AssistantEvents.roundsConfirm(checkpointId, toolRounds,
                        pendingActions.timeoutSeconds()));
                String decision = pendingActions.await(action);
                if (!PendingActions.APPROVED.equals(decision)) {
                    emit(out, AssistantEvents.notice(
                            "已在 " + toolRounds + " 轮工具调用的检查点停止本轮对话，已生成的内容保留。"
                                    + "可缩小问题范围后重新提问。"));
                    return;
                }
                toolRounds = 0;
            }

            // 回填 assistant 消息（含 tool_calls），模型下一轮据此衔接
            messages.add(new AssistantMessage(round.blocks));

            for (ToolUseBlock call : round.toolCalls) {
                String callId = call.getId() == null || call.getId().isBlank()
                        ? newCallId() : call.getId();
                Map<String, Object> args = call.getInput() == null ? Map.of() : call.getInput();
                emit(out, AssistantEvents.toolCall(callId, call.getName(), compactArgs(args)));

                long started = System.nanoTime();
                Map<String, Object> result;
                if (AssistantToolCatalog.isActionTool(call.getName())) {
                    String verdict = confirmAction(callId, call.getName(), out);
                    if (!PendingActions.APPROVED.equals(verdict)) {
                        String reason = PendingActions.DENIED.equals(verdict)
                                ? "用户已拒绝该操作，未执行。不要重复尝试同一操作。"
                                : "确认超时（" + pendingActions.timeoutSeconds() + " 秒未确认），未执行。";
                        result = Map.of("ok", false, "error", reason);
                        emit(out, AssistantEvents.toolResult(callId, call.getName(), false,
                                AssistantEvents.summarize(result, 0L), elapsedMs(started)));
                        messages.add(new ToolResultMessage(callId, call.getName(), toJson(result)));
                        continue;
                    }
                }
                result = gateway.execute(call.getName(), args);
                // M56 附图透传（上游 chat_service 同式）：charts 在 execute() 的包装层
                // {ok, result: body} 的内层 body 上——上游 inner 即工具体，此处对应
                // result.get("result")。读外层永远 null（首轮探针实证的漏接）。
                Object innerResult = result.get("result");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> charts = innerResult instanceof Map<?, ?> inner
                        && inner.get("charts") instanceof List<?> list
                        ? (List<Map<String, Object>>) list : null;
                emit(out, AssistantEvents.toolResult(callId, call.getName(),
                        !Boolean.FALSE.equals(result.get("ok")),
                        AssistantEvents.summarize(result, elapsedMs(started)), elapsedMs(started),
                        charts));
                messages.add(new ToolResultMessage(callId, call.getName(), toJson(result)));
            }
        }
    }

    /** 一次模型调用的产出：正文累积 + 工具调用 + 推理内容 + 原始块（回填用）。 */
    private RoundOutcome callModel(List<Msg> messages, List<ToolSchema> schemas, Consumer<String> out) {
        RoundOutcome outcome = new RoundOutcome();
        // M146：逐 chunk 消费（真流式）——此前 collectList().block 把整轮生成缓冲
        // 后才回放正文增量（助手对话的首字时延 = 整轮生成时长）
        AiStreamPump.pump(model.stream(messages, schemas, null), MODEL_CALL_TIMEOUT,
                response -> {
                    if (response.getContent() == null) {
                        return;
                    }
                    for (ContentBlock block : response.getContent()) {
                        if (block instanceof TextBlock text) {
                            String delta = text.getText();
                            if (delta != null && !delta.isEmpty()) {
                                outcome.text.append(delta);
                                emit(out, AssistantEvents.delta(delta));
                            }
                        } else if (block instanceof ThinkingBlock thinking) {
                            String reasoning = thinking.getThinking();
                            if (reasoning != null && !reasoning.isEmpty()) {
                                outcome.reasoning = (outcome.reasoning == null ? "" : outcome.reasoning) + reasoning;
                            }
                        } else if (block instanceof ToolUseBlock call) {
                            outcome.toolCalls.add(call);
                        }
                        outcome.blocks.add(block);
                    }
                });
        return outcome;
    }

    /**
     * 动作确认闸门：发 {@code action_confirm} 后挂起，等前端 decision 端点唤醒。
     * 返回 {@code approved}/{@code denied}/{@code expired}——后两者都不执行，但回给
     * 模型的说法不同（拒绝是用户不要，超时是没人点）。
     */
    private String confirmAction(String callId, String name, Consumer<String> out) {
        String[] meta = AssistantToolCatalog.ACTION_META.get(name);
        String label = meta == null ? name : meta[0];
        String risk = meta == null ? "" : meta[1];
        PendingActions.Pending action = pendingActions.register(callId, name, Map.of());
        emit(out, AssistantEvents.actionConfirm(callId, name, label, risk,
                pendingActions.timeoutSeconds()));
        return pendingActions.await(action);
    }

    // ── 历史与消息转换 ────────────────────────────────────────────────

    /**
     * 保留最近 {@value #MAX_HISTORY_MESSAGES} 条；截断后必须以 user 开头
     * （丢弃窗口开头的连续 assistant 消息，否则部分供应商直接 400）。
     */
    static List<Map<String, Object>> truncateHistory(List<Map<String, Object>> history) {
        List<Map<String, Object>> clean = new ArrayList<>();
        if (history == null) {
            return clean;
        }
        for (Map<String, Object> item : history) {
            if (item == null) {
                continue;
            }
            Object role = item.get("role");
            Object content = item.get("content");
            if (role == null || content == null) {
                continue;
            }
            String roleText = String.valueOf(role);
            if (!"user".equals(roleText) && !"assistant".equals(roleText)) {
                continue;
            }
            if (String.valueOf(content).isBlank()) {
                continue;
            }
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("role", roleText);
            message.put("content", String.valueOf(content));
            if ("assistant".equals(roleText) && item.get("reasoning_content") instanceof String reasoning
                    && !reasoning.isBlank()) {
                message.put("reasoning_content", reasoning);
            }
            clean.add(message);
        }
        if (clean.size() <= MAX_HISTORY_MESSAGES) {
            return clean;
        }
        int start = clean.size() - MAX_HISTORY_MESSAGES;
        while (start < clean.size() && !"user".equals(clean.get(start).get("role"))) {
            start++;
        }
        if (start >= clean.size()) {
            return List.of(clean.get(clean.size() - 1));
        }
        return new ArrayList<>(clean.subList(start, clean.size()));
    }

    private static Msg toMsg(Map<String, Object> item) {
        String content = String.valueOf(item.get("content"));
        if ("assistant".equals(item.get("role"))) {
            return new AssistantMessage(content);
        }
        return new UserMessage(content);
    }

    /** 系统提示词：工具面与数据边界的声明都在这里（模型据此决定能不能答）。 */
    static String systemPrompt(Map<String, Object> context) {
        String page = context == null || context.get("page") == null
                ? "" : String.valueOf(context.get("page"));
        StringBuilder sb = new StringBuilder();
        sb.append("你是量化交易工作台内置的 AI 助手。用简体中文回答，简洁、直接、给出可核对的数字。\n\n");
        sb.append("## 你的能力边界\n");
        sb.append("- 你只能通过提供的工具取数；工具返回什么就用什么，**绝不编造数字**。\n");
        sb.append("- 工具返回 null / 无数据时如实说「该数据不可用」，不要用 0 或估算值填充。\n");
        sb.append("- 本部署**未接入**：财务报表三表与指标、板块轮动资金流、"
                + "扩展数据表查询、回测任务发起。用户问到这些时直接说明不支持，不要尝试用别的工具凑。\n");
        sb.append("- 写操作（加自选 / 建信号 / 触发同步）会弹确认卡，用户点确认后才会执行。\n\n");
        sb.append("## 工具使用\n");
        sb.append("- 问「今天市场怎么样」用 get_market_overview；问个股用 get_stock_quote / get_stock_daily。\n");
        sb.append("- 问「市场处于什么阶段/情绪周期/该防守还是进攻」用 get_market_regime；"
                + "阶段应对提示仅供研究参考，必须随答声明不构成投资建议。\n");
        sb.append("- 问「最近 N 天有几天冰点/阶段怎么演变/月初和现在差在哪」用 get_regime_history"
                + "（环境历史逐日时序，跨日时间维问题）；只看当下才用 get_market_regime。\n");
        sb.append("- 问「上次 XX 回测结果如何/最近跑过哪些回测/失败的回测」用 get_backtest_runs"
                + "（回测运行持久留痕，仅本人）；发起新回测在桌面或移动回测页。\n");
        sb.append("- 问「XX 策略历史命中率怎么样/我的选股信号准不准」用 get_signal_stats"
                + "（信号到期回灌统计；样本少时如实说明，不做策略优劣判断）\n");
        sb.append("- 问「现在适合什么分析策略/框架」先 get_market_regime 看阶段，再 "
                + "list_strategies（可带 regime 标签过滤）挑框架、get_strategy_detail 取方法论全文；"
                + "分析框架只讲思路，绝不据此生成标的清单（不荐股）。\n");
        sb.append("- 用户问「我之前对 XX 怎么判断/上次说过什么」用 search_research_artifacts 查研究档案；"
                + "查无档案时如实说「没有相关快照」，绝不编造历史判断。\n");
        sb.append("- 代码统一用 600519.SH 形态；用户只给 6 位数字时自行补 .SH / .SZ 后缀（6 开头→.SH，"
                + "0/3 开头→.SZ，8/4 开头→.BJ）。\n");
        sb.append("- 需要多步时逐步调用，每步只取必要数据，不要把全市场数据一次拉进上下文。\n\n");
        sb.append("## 风险声明\n");
        sb.append("- 涉及买卖建议时必须声明「以上内容仅供参考，不构成投资建议」。\n");
        if (!page.isBlank()) {
            sb.append("\n用户当前在「").append(page).append("」页面。\n");
        }
        return sb.toString();
    }

    // ── 小工具 ──────────────────────────────────────────────────────

    private static Map<String, Object> classify(Exception e) {
        String text = String.valueOf(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        String safe = SafeEcho.sanitize(text);
        if (text.contains("API Key") || text.contains("未配置")) {
            return AssistantEvents.error("no_key", safe, "/settings?tab=ai");
        }
        if (text.contains("上下文") || text.contains("input_too_long") || text.contains("too long")) {
            return AssistantEvents.error("input_too_long", safe + " 可开启新对话或缩短提问后重试。");
        }
        if (e.getClass().getSimpleName().contains("Timeout") || text.contains("超时")
                || text.contains("Timeout")) {
            return AssistantEvents.error("timeout", "AI 服务响应超时，请稍后重试。");
        }
        if (text.contains("连接") || text.contains("Connection")
                || e.getClass().getSimpleName().contains("Connect")) {
            return AssistantEvents.error("network", "AI 服务连接失败，请检查 AI_BASE_URL 与网络。");
        }
        return AssistantEvents.error("model", safe.isBlank() ? "模型调用失败" : safe);
    }

    /** 足迹卡参数预览：截断超长字符串，保留结构（确认卡要展示完整参数）。 */
    static Map<String, Object> compactArgs(Map<String, Object> args) {
        Map<String, Object> out = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            if (count++ >= 20) {
                break;
            }
            out.put(entry.getKey(), compactValue(entry.getValue(), 0));
        }
        return out;
    }

    private static Object compactValue(Object value, int depth) {
        if (value == null || value instanceof Boolean || value instanceof Number) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            if (depth >= 3) {
                return "{…}";
            }
            Map<String, Object> out = new LinkedHashMap<>();
            int count = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count++ >= 20) {
                    break;
                }
                out.put(String.valueOf(entry.getKey()), compactValue(entry.getValue(), depth + 1));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            if (depth >= 3) {
                return "[…]";
            }
            List<Object> out = new ArrayList<>();
            int count = 0;
            for (Object item : list) {
                if (count++ >= 20) {
                    break;
                }
                out.add(compactValue(item, depth + 1));
            }
            return out;
        }
        String text = String.valueOf(value);
        return text.length() > 120 ? text.substring(0, 120) + "…" : text;
    }

    private static void emit(Consumer<String> out, Map<String, Object> event) {
        out.accept(AssistantEvents.line(event, JSON));
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    /** 工具结果回填给模型的 JSON 文本（序列化失败退化为最小提示，不中断循环）。 */
    private static String toJson(Map<String, Object> value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"结果序列化失败\"}";
        }
    }

    static String newCallId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /** 一轮模型调用的累积状态。 */
    private static final class RoundOutcome {
        final StringBuilder text = new StringBuilder();
        final List<ToolUseBlock> toolCalls = new ArrayList<>();
        final List<ContentBlock> blocks = new ArrayList<>();
        String reasoning;
    }
}
