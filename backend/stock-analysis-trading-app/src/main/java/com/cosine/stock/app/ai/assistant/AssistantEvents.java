package com.cosine.stock.app.ai.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 助手 NDJSON 事件工厂（TSP {@code app/custom/assistant/__init__.py} 协议对偶）。
 *
 * <p><b>大小写分域——本类存在的首要原因</b>：同一份助手数据面在两个端点上用两套命名，
 * 混用即静默失效：
 * <ul>
 *   <li>{@code POST /chat} 的 NDJSON 事件是 <b>snake_case</b>（{@code call_id} /
 *       {@code elapsed_ms} / {@code expires_in} / {@code reasoning_content}）</li>
 *   <li>{@code GET|PUT /sessions} 的载荷是 <b>camelCase</b>（{@code activeId} /
 *       {@code createdAt} / {@code callId} / {@code elapsedMs}）</li>
 * </ul>
 * 原因是前端两处代码来源不同：{@code client.ts} 手写 NDJSON 解析并按 snake 取键，
 * {@code store.ts} 的会话结构则与 localStorage 同形（camel）。本类只产出前者。
 *
 * <p>事件契约（每行一个 JSON，行尾 {@code \n}）：
 * <pre>
 * {"type":"notice","message":"..."}                    历史截断等提示
 * {"type":"tool_call","call_id","name","args"}         工具调用开始（前端足迹卡）
 * {"type":"tool_result","call_id","name","ok","summary","elapsed_ms"}
 * {"type":"action_confirm","call_id","name","label","risk","expires_in"}
 * {"type":"rounds_confirm","call_id","reached","expires_in"}
 * {"type":"delta","content":"..."}                     正文增量（可多次）
 * {"type":"assistant_context","reasoning_content","reasoning_context"}
 * {"type":"error","kind","message","hint?"}            no_key/provider/input_too_long/model/timeout/network
 * {"type":"done"}                                      本轮结束（含失败）——前端靠它把残留 awaiting 收敛为 denied
 * {"type":"ping"}                                      空闲心跳（前端静默忽略）
 * </pre>
 */
public final class AssistantEvents {

    /** 心跳行。推理模型思考期流上可能数分钟零字节，反代/浏览器按空闲超时切连接。 */
    public static final String PING = "{\"type\":\"ping\"}";

    private AssistantEvents() {
    }

    /** 历史截断提示（前端居中灰字）。 */
    public static Map<String, Object> notice(String message) {
        Map<String, Object> event = event("notice");
        event.put("message", message);
        return event;
    }

    /** 工具调用开始：前端据此在足迹卡上追加一条 running 记录。 */
    public static Map<String, Object> toolCall(String callId, String name, Map<String, Object> args) {
        Map<String, Object> event = event("tool_call");
        event.put("call_id", callId);
        event.put("name", name);
        event.put("args", args == null ? Map.of() : args);
        return event;
    }

    /** 工具结果：{@code summary} 是一行摘要（不回传原始大 JSON），{@code ok=false} 时前端标红。 */
    public static Map<String, Object> toolResult(String callId, String name, boolean ok,
                                                 String summary, long elapsedMs) {
        return toolResult(callId, name, ok, summary, elapsedMs, null);
    }

    /**
     * 工具结果（M56 附图形态）：{@code result.charts} 透传进事件（上游 chat_service
     * 同式）——vendor 助手 DailyChartCard 据此自动附图。charts null/空 → 键缺省
     * （不附空数组）。
     */
    public static Map<String, Object> toolResult(String callId, String name, boolean ok,
                                                 String summary, long elapsedMs,
                                                 List<Map<String, Object>> charts) {
        Map<String, Object> event = event("tool_result");
        event.put("call_id", callId);
        event.put("name", name);
        event.put("ok", ok);
        event.put("summary", summary);
        event.put("elapsed_ms", elapsedMs);
        if (charts != null && !charts.isEmpty()) {
            event.put("charts", charts);
        }
        return event;
    }

    /**
     * 动作确认卡：写操作执行前挂起，等用户点按 {@code POST /actions/{call_id}/decision}。
     * {@code expires_in} 前端不消费（超时文案硬编码 120s），但契约仍下发以免前端日后取用。
     */
    public static Map<String, Object> actionConfirm(String callId, String name, String label,
                                                    String risk, int expiresInSeconds) {
        Map<String, Object> event = event("action_confirm");
        event.put("call_id", callId);
        event.put("name", name);
        event.put("label", label);
        event.put("risk", risk);
        event.put("expires_in", expiresInSeconds);
        return event;
    }

    /**
     * 轮次检查点：连续 N 轮工具调用仍未完成时弹「继续/停止」。
     * 与动作确认复用同一决策端点，但前端渲染成合成足迹记录（{@code name: '__rounds'}）。
     */
    public static Map<String, Object> roundsConfirm(String callId, int reached, int expiresInSeconds) {
        Map<String, Object> event = event("rounds_confirm");
        event.put("call_id", callId);
        event.put("reached", reached);
        event.put("expires_in", expiresInSeconds);
        return event;
    }

    /** 正文增量。前端按到达顺序追加到当前 assistant 段。 */
    public static Map<String, Object> delta(String content) {
        Map<String, Object> event = event("delta");
        event.put("content", content);
        return event;
    }

    /**
     * 隐藏的模型上下文（推理模型思考内容）：前端不渲染，但随正文段持久化，
     * 后续提问原样回传（DeepSeek 思考模式要求工具轮的 reasoning_content 回传，否则 400）。
     */
    public static Map<String, Object> assistantContext(String reasoningContent, String reasoningContext) {
        Map<String, Object> event = event("assistant_context");
        event.put("reasoning_content", reasoningContent);
        event.put("reasoning_context", reasoningContext);
        return event;
    }

    /**
     * 错误事件。{@code kind} 决定前端标题与是否显示重试：
     * {@code no_key}/{@code provider} 隐藏重试（重试也没用），其余可重试。
     */
    public static Map<String, Object> error(String kind, String message) {
        return error(kind, message, null);
    }

    public static Map<String, Object> error(String kind, String message, String hint) {
        Map<String, Object> event = event("error");
        event.put("kind", kind);
        event.put("message", message);
        if (hint != null && !hint.isBlank()) {
            event.put("hint", hint);
        }
        return event;
    }

    /** 本轮结束标记——<b>必须发</b>，即使前面已经发过 error：前端靠它收尾并收敛残留确认卡。 */
    public static Map<String, Object> done() {
        return event("done");
    }

    /** 把事件序列化为一行 NDJSON（含行尾 {@code \n}）。 */
    public static String line(Map<String, Object> event, ObjectMapper json) {
        try {
            return json.writeValueAsString(event) + "\n";
        } catch (Exception e) {
            // 序列化失败不能中断整条流（一个坏事件不该让对话哑掉），退化为最小可解析行。
            return "{\"type\":\"error\",\"kind\":\"model\",\"message\":\"事件序列化失败\"}\n";
        }
    }

    /** 工具足迹卡的一行摘要（前端展示用，不回传原始 JSON）。 */
    public static String summarize(Map<String, Object> result, long elapsedMs) {
        if (result == null) {
            return "无返回";
        }
        Object okValue = result.get("ok");
        boolean ok = okValue == null || Boolean.TRUE.equals(okValue) || "true".equals(String.valueOf(okValue));
        Object error = result.get("error");
        if (!ok && error != null) {
            String text = String.valueOf(error);
            return "失败: " + (text.length() > 120 ? text.substring(0, 120) + "…" : text);
        }
        Object summary = result.get("summary");
        if (summary != null && !String.valueOf(summary).isBlank()) {
            return String.valueOf(summary);
        }
        Object resultBody = result.get("result");
        String rows = sizeHint(resultBody);
        return rows == null ? "完成（" + elapsedMs + "ms）" : rows + "（" + elapsedMs + "ms）";
    }

    /** 结果体规模提示：list 取条数，map 取 key 数，标量不给提示。 */
    private static String sizeHint(Object body) {
        if (body instanceof List<?> list) {
            return list.size() + " 条";
        }
        if (body instanceof Map<?, ?> map) {
            return map.isEmpty() ? "无数据" : map.size() + " 个字段";
        }
        if (body instanceof String text) {
            return text.isBlank() ? "无数据" : null;
        }
        return body == null ? "无数据" : null;
    }

    private static Map<String, Object> event(String type) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", type);
        return map;
    }
}
