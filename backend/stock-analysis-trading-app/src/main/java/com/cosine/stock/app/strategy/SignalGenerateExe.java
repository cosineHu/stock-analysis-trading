package com.cosine.stock.app.strategy;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.signal.SignalAiDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * AI 信号/策略定义生成（STRATEGY-501 信号级；上游 api/signals.py
 * {@code ai_generate_signal} + custom_signals_ai.py {@code build_messages} +
 * api/strategy.py {@code ai_test}/{@code build} 两步面直移）。
 *
 * <p><b>架构适配（诚实边界）</b>：上游生成 Python 策略源码走 sidecar 沙箱编译；
 * 本仓无 Python 执行面（code/validate、code/save 永久拒，部署形态差异）——
 * 生成的对象是本仓<b>声明式信号定义</b>（{name, conditions}，字段/操作符白名单
 * 校验），落盘走既有信号库 save 面即编译生效：通过校验的定义必有验证手段，
 * 「存在即是一批跑不起来的策略」的拒面理由不再成立。
 *
 * <p>LLM 调用：{@link ModelFactory#isConfigured} fail-closed 前置（AGENTS.md
 * AI 域纪律——装配空 key Model bean 时仅判 null 不够）；流式调用逐 chunk 收集
 * （{@code toIterable} 阻塞迭代在虚拟线程面安全），JSON 三级容错解析交 domain。
 */
@Component
public class SignalGenerateExe {

    private final Model model;
    private final ModelFactory modelFactory;
    private final String aiApiKey;
    private final String aiBaseUrl;
    private final String aiModelName;

    public SignalGenerateExe(Model model, ModelFactory modelFactory,
                             @Value("${AI_API_KEY:}") String aiApiKey,
                             @Value("${AI_BASE_URL:}") String aiBaseUrl,
                             @Value("${AI_MODEL_NAME:}") String aiModelName) {
        this.model = model;
        this.modelFactory = modelFactory;
        this.aiApiKey = aiApiKey;
        this.aiBaseUrl = aiBaseUrl;
        this.aiModelName = aiModelName;
    }

    // ── AI 连通性探测（上游 POST /api/strategies/ai/test 直移）──────────

    /**
     * 小提示词探测：{@code {ok, model, response[:80]}} | {@code {ok:false,
     * error, error_type}}（ok:false 是<b>正常返回</b>不是异常——上游同语义）。
     */
    public Map<String, Object> probe() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!configured()) {
            out.put("ok", false);
            out.put("error", "AI API Key 未配置, 请在设置页配置");
            out.put("error_type", "NotConfigured");
            return out;
        }
        try {
            String text = callLlm(List.of(
                    new UserMessage("Reply exactly: OK")), 0.0, 8);
            out.put("ok", true);
            out.put("model", aiModelName == null || aiModelName.isBlank()
                    ? "default" : aiModelName);
            out.put("response", text.length() > 80 ? text.substring(0, 80) : text);
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", SafeEcho.sanitize(
                    e.getMessage() == null ? e.toString() : e.getMessage()));
            out.put("error_type", e.getClass().getSimpleName());
        }
        return out;
    }

    // ── 信号生成（上游 POST /api/custom-signals/ai/generate 直移）────────

    /**
     * 自然语言 → {name, conditions}（<b>不落盘</b>——返回给前端回填表单，
     * 用户确认后走常规 save）。描述空/超 500 字 → 400；AI 未配置 → 400
     * （非流式面，上游 RuntimeError→400 同语义）。
     */
    public Map<String, Object> generateSignal(String description, String direction,
                                              String rules) {
        SignalAiDefinition.Definition definition =
                generateDefinition(description, direction, rules);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", definition.name());
        out.put("conditions", definition.conditionsAsMaps());
        return out;
    }

    /**
     * 自然语言 → 声明式定义（checkpoint §二十三：ai/iterate 闭环的生成步复用）。
     * 描述空/超 500 字 → 400；AI 未配置 → 400（上游 RuntimeError→400 同语义）；
     * LLM 文本经三级容错提取 + 白名单校验——<b>实测修复</b>：原实现把文本直传
     * {@code parseAndValidate}，而其契约入参是已解析 Map，真实调用恒
     * 「AI 返回的 JSON 不是对象」400。
     */
    public SignalAiDefinition.Definition generateDefinition(String description,
                                                            String direction, String rules) {
        String desc = description == null ? "" : description.strip();
        if (desc.isEmpty()) {
            throw new BizException("SIGNAL-AI-002", "请先描述信号思路");
        }
        if (desc.length() > SignalAiDefinition.MAX_DESCRIPTION) {
            throw new BizException("SIGNAL-AI-002",
                    "描述过长（最多 " + SignalAiDefinition.MAX_DESCRIPTION + " 字）");
        }
        requireConfigured();
        String prompt = desc;
        if (rules != null && !rules.isBlank()) {
            prompt = desc + "\n\n补充规则：\n" + rules.strip();
        }
        String text = callLlm(List.of(
                new SystemMessage(systemPrompt(direction)),
                new UserMessage(prompt)), 0.2, null);
        return SignalAiDefinition.parseAndValidate(extractJsonObject(text));
    }

    // ── 两步策略构建（上游 POST /api/strategies/build|build/stream 直移，
    //    产物 = 声明式信号定义而非 Python 源码）─────────────────────────

    /**
     * 两步构建：step1 name/description/direction/rules → 完整定义；
     * step2 current_code(本仓 JSON 定义) + instruction → 修改后的定义。
     * 返回 {name, conditions, note}——note 明示保存走信号库（无 Python 代码面）。
     */
    public Map<String, Object> buildDefinition(int step, String name, String description,
                                               String direction, String rules,
                                               String currentCode, String instruction,
                                               Consumer<String> deltaSink) {
        // 参数校验先于 AI 配置闸（无效 step 400 优先于 AI-001）
        String prompt = buildPrompt(step, name, description, direction, rules,
                currentCode, instruction);
        requireConfigured();
        List<Msg> messages = List.of(new SystemMessage(systemPrompt(direction)),
                new UserMessage(prompt));
        String text = streamLlm(messages, 0.2, null, deltaSink);
        SignalAiDefinition.Definition definition =
                SignalAiDefinition.parseAndValidate(extractJsonObject(text));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", definition.name().isBlank() && name != null && !name.isBlank()
                ? name : definition.name());
        out.put("conditions", definition.conditionsAsMaps());
        out.put("note", "声明式信号定义：保存走信号库 /api/custom-signals（本部署无 Python 代码面，"
                + "code/save 保持拒绝）；条件通过白名单校验，落盘即编译生效");
        return out;
    }

    /** 上游 _build_prompt 两步语义适配（声明式定义版）。 */
    private String buildPrompt(int step, String name, String description,
                               String direction, String rules, String currentCode,
                               String instruction) {
        if (step == 1) {
            return "请根据以下用户输入生成信号定义 JSON：\n\n"
                    + "策略名称：" + safe(name) + "\n"
                    + "策略描述：" + safe(description) + "\n"
                    + "策略方向：" + safe(direction) + "\n"
                    + "策略规则：\n" + safe(rules) + "\n\n"
                    + "输出要求：\n"
                    + "1. 只输出一个 JSON 对象：{\"name\": \"简短中文信号名(≤30字)\", \"conditions\": ["
                    + "{\"left\": \"字段\", \"op\": \"运算符\", \"right\": \"数字字符串或field:字段\", "
                    + "\"leftDays\": 0, \"rightDays\": 0}]}\n"
                    + "2. 多条件是「且」关系；至少 1 个、最多 " + SignalAiDefinition.MAX_CONDITIONS + " 个。\n"
                    + "3. 禁止输出 Python 代码、markdown 代码块或任何解释。";
        }
        if (step == 2) {
            return "以下是现有的信号定义 JSON：\n```json\n" + safe(currentCode)
                    + "\n```\n\n用户修改要求：" + safe(instruction)
                    + "\n\n请输出修改后的完整 JSON 定义（结构与字段白名单同上，只输出 JSON，"
                    + "禁止解释或 markdown 代码块）。";
        }
        throw new BizException("STRATEGY-002", "无效步骤: " + step + "（须为 1 或 2）");
    }

    // ── 迭代诊断轮（checkpoint §二十三：ai/iterate 闭环的诊断步）────────

    /** 诊断轮产物：变更说明一行 + 改进后的完整定义。 */
    public record IterationProposal(String changeSummary,
                                    SignalAiDefinition.Definition definition) {
    }

    /**
     * 迭代诊断（上游 ai_iterator.py {@code _iteration_messages} +
     * {@code _ITERATION_SUFFIX} 声明式适配）：原始需求 + 当前定义 JSON +
     * 回测证据 → 一行变更说明 + 改进定义。输出契约：第一行说明、随后 JSON
     * （提取器对前导散文/围栏逐级容忍）。校验失败抛 IllegalArgumentException
     * （调用方记轮次证据不中断——上游 improved.validate 失败同语义）。
     */
    public IterationProposal diagnose(String direction, String originalRequirement,
                                      String currentJson, String evidenceText) {
        requireConfigured();
        String prompt = "原始需求:\n" + originalRequirement.strip() + "\n\n"
                + "当前信号定义:\n" + currentJson.strip() + "\n\n"
                + "上一轮回测指标（改动前基线证据）:\n" + evidenceText.strip() + "\n\n"
                + "请依据指标诊断当前定义的短板（交易次数过少/回撤过大/胜率低等），"
                + "输出改进后的完整信号定义；若已无明显改进空间，原样输出当前定义。\n\n"
                + "迭代纪律（不可违反）:\n"
                + "1. 改动依据必须来自回测指标，不凭想象调参。\n"
                + "2. 一次只改一个主题（先修一个短板）。\n"
                + "3. 第一行输出一句话变更说明（不超过 80 字；无改动写「无改动」），"
                + "第二行起只输出完整 JSON 定义，禁止 markdown 代码块。";
        String text = callLlm(List.of(
                new SystemMessage(systemPrompt(direction)),
                new UserMessage(prompt)), 0.3, null);
        SignalAiDefinition.Definition definition =
                SignalAiDefinition.parseAndValidate(extractJsonObject(text));
        return new IterationProposal(changeSummaryOf(text), definition);
    }

    /** 变更说明 = 首个「{」之前的文字一行化、截 120（上游 _extract_summary 适配）。 */
    private static String changeSummaryOf(String text) {
        int brace = text.indexOf('{');
        String pre = brace >= 0 ? text.substring(0, brace) : text;
        List<String> lines = new ArrayList<>();
        for (String line : pre.split("\\r?\\n")) {
            if (!line.strip().isEmpty()) {
                lines.add(line.strip());
            }
        }
        String joined = String.join(" ", lines);
        return joined.length() > 120 ? joined.substring(0, 120) : joined;
    }

    // ── LLM 调用与提示词 ─────────────────────────────────────────────

    private boolean configured() {
        return modelFactory.isConfigured(aiApiKey, aiBaseUrl, aiModelName);
    }

    private void requireConfigured() {
        if (!configured()) {
            throw new BizException("AI-001", "AI API Key 未配置, 请在设置页配置");
        }
    }

    /** 阻塞收集全量文本（非流式面）。 */
    private String callLlm(List<Msg> messages, double temperature, Integer maxTokens) {
        return streamLlm(messages, temperature, maxTokens, null);
    }

    /** 流式收集（deltaSink 非空时逐 chunk 回调——build/stream 面）。 */
    private String streamLlm(List<Msg> messages, double temperature, Integer maxTokens,
                             Consumer<String> deltaSink) {
        StringBuilder text = new StringBuilder();
        GenerateOptions.Builder options =
                GenerateOptions.builder().temperature(temperature);
        if (maxTokens != null) {
            options.maxTokens(maxTokens);
        }
        try {
            // Flux.toIterable：阻塞迭代（虚拟线程面安全），逐 chunk 可回调
            for (ChatResponse response : model.stream(messages, null, options.build()).toIterable()) {
                if (response.getContent() == null) {
                    continue;
                }
                for (ContentBlock block : response.getContent()) {
                    if (block instanceof TextBlock t && t.getText() != null
                            && !t.getText().isEmpty()) {
                        text.append(t.getText());
                        if (deltaSink != null) {
                            deltaSink.accept(t.getText());
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            throw new BizException("AI-001", "AI 生成失败: "
                    + SafeEcho.sanitize(
                    e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        return text.toString();
    }

    /** 上游 custom_signals_ai._SYSTEM_TEMPLATE 适配版（本仓行情白名单 + 双 cross 操作符）。 */
    private String systemPrompt(String direction) {
        boolean shortBias = "short".equalsIgnoreCase(direction);
        return """
                你是A股量化信号设计专家。用户会描述一个信号思路，你要把它拆解为布尔条件组合（多条件之间是「且」关系，即同时满足），并输出结构化 JSON 供系统编译为选股/回测/监控信号。

                可用字段（白名单，只能使用以下字段，禁止自造或使用白名单之外的字段）：
                行情: close(收盘价), change_pct(涨跌幅), volume(成交量), amount(成交额), turnover_rate(换手率), consecutive_limit_ups(连板天数)

                运算符（op）：>  >=  <  <=  ==  cross_up(上穿前值)  cross_down(下穿前值)

                右值（right）：
                - 数字：写字符串形式，如 "2"、"3000"、"0.05"
                - 另一字段：必须带 "field:" 前缀，如 "field:close"；严禁裸写字段名

                日期偏移（leftDays / rightDays）：取 N 个交易日前的值，0 = 当日最新；范围 0~60。只有明确需要「前N日」时才使用偏移。

                要求：
                1. 只输出一个 JSON 对象，禁止 markdown 代码块、禁止任何解释或多余文字。
                2. JSON 结构固定为：
                {"name": "简短中文信号名称(≤30字)", "conditions": [
                  {"left": "字段", "op": "运算符", "right": "数字字符串或field:字段", "leftDays": 0, "rightDays": 0}
                ]}
                   示例（右值引用另一字段时必须带 field: 前缀）：
                   {"name": "放量上涨", "conditions": [
                     {"left": "change_pct", "op": ">", "right": "3", "leftDays": 0, "rightDays": 0},
                     {"left": "volume", "op": ">", "right": "field:volume", "leftDays": 5, "rightDays": 0}
                   ]}
                3. conditions 至少 1 个、最多 8 个；优先用最少的条件表达清晰的思路。
                4. 多条件必须能同时满足，不要输出互相矛盾的条件。%s""".formatted(shortBias
                ? "\n5. 用户要求做空方向：条件语义按「满足时视为走弱/卖出参考」理解，输出同一 JSON 结构。"
                : "");
    }

    private static String safe(String value) {
        return value == null ? "" : value.strip();
    }

    // ── LLM 文本 → JSON 三级容错提取（上游 _extract_json_object 直移；
    //    Jackson 在 app 层——domain 生产面零序列化依赖）──────────────────

    private static final Pattern FENCED_JSON_RE =
            Pattern.compile("```(?:json)?\\s*\\n?(.*?)```",
                    Pattern.DOTALL);
    private static final ObjectMapper JSON =
            new ObjectMapper();

    /** 整段 → markdown 围栏内 → 首个 {...} 平衡块；逐级配尾随垃圾/尾逗号修复。 */
    static Object extractJsonObject(String text) {
        String source = text == null ? "" : text;
        List<String> candidates = new ArrayList<>();
        String stripped = source.strip();
        if (!stripped.isEmpty()) {
            candidates.add(stripped);
        }
        var matcher = FENCED_JSON_RE.matcher(source);
        while (matcher.find()) {
            String fenced = matcher.group(1).strip();
            if (!candidates.contains(fenced)) {
                candidates.add(fenced);
            }
        }
        String brace = firstBraceBlock(source);
        if (brace != null && !candidates.contains(brace.strip())) {
            candidates.add(brace.strip());
        }
        for (String candidate : candidates) {
            Object parsed = tryParseJson(candidate);
            if (parsed != null) {
                return parsed;
            }
        }
        throw new BizException("SIGNAL-AI-002", "AI 返回的不是合法 JSON");
    }

    private static Object tryParseJson(String candidate) {
        List<String> variants = new ArrayList<>();
        variants.add(candidate.strip());
        int last = candidate.lastIndexOf('}');
        if (last >= 0 && last < candidate.length() - 1) {
            variants.add(candidate.substring(0, last + 1).strip());
        }
        for (String v : variants) {
            if (v.isEmpty()) {
                continue;
            }
            Object parsed = silentParse(v);
            if (parsed != null) {
                return parsed;
            }
            String cleaned = v.replaceAll(",\\s*([}\\]])", "$1");
            if (!cleaned.equals(v)) {
                parsed = silentParse(cleaned);
                if (parsed != null) {
                    return parsed;
                }
            }
        }
        return null;
    }

    private static Object silentParse(String json) {
        try {
            return JSON.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstBraceBlock(String text) {
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return text.substring(start);
    }
}
