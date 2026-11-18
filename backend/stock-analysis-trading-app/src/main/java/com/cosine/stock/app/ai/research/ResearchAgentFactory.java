package com.cosine.stock.app.ai.research;

import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.factor.FactorBacktestExe;
import com.cosine.stock.app.strategy.StrategyLibrary;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.screener.ScreenerRunRepository;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.extensions.model.openai.OpenAIChatModel;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 研究 Agent 工厂（票 M6-04，spec 架构落点）：每会话一个 ReActAgent（Toolkit 每会话
 * 构建——自研 {@link ResearchTools} ×4 + fuyao MCP ×4 密钥归属），Model 进程内
 * 单例跨会话共享（agentscope「Model 无状态可共享」语义）。
 *
 * <p><b>为何自建 stream(true) 模型而不用 M5 的 expertModel bean</b>：M5 结构化输出
 * 需要 stream=false（非流式 JSON），研究会话要 TEXT_BLOCK_DELTA 逐字流式——同一
 * OpenAIChatModel 两种流式诉求拆两个实例，env 三变量同源（AI_API_KEY/BASE_URL/
 * MODEL_NAME）。三变量缺失 → {@link ModelFactory#isConfigured} 口径 fail-closed，
 * create 会话时引导报错（AiPingQryExe 同款）。
 */
@Component
public class ResearchAgentFactory {

    private static final Logger log = LoggerFactory.getLogger(ResearchAgentFactory.class);

    /**
     * neutral 角色系统提示词（票 M6-04 原文；M8-04 起即角色库 neutral 锚——
     * 文本一经发布不改，其余角色见 {@link ResearchRoles}）：工具面/约定/披露
     * （§10.8 风险提示）内聚于此。
     */
    static final String SYS_PROMPT = """
            你是量化交易工作台内的 A 股研究助手。工作台已注入以下工具：
            - get_indicators(symbol, days)：单标的近 N 日盘后 enriched 指标行；
            - run_screener(strategy_id, top)：选股策略当日运行快照（命中数与 Top 标的）；
            - run_backtest(strategy_id, symbols, start, end)：同步执行策略回测，返回 run_id 与核心指标；
            - get_factor_ic(factor_name, days)：单因子 IC 检验；
            - 另有同花顺 fuyao 官方数据工具（行情/财务/估值/板块/热榜/龙虎榜/标的检索等，get_a_share_* / get_fund_* / get_meta_* 前缀）。
            使用约定：
            1. 涉及具体标的的数据问题，优先用工具取真实数据，不要编造数字；引用数据时注明日期区间。
            2. 用户提到公司中文名时，先用 get_meta_tickers_search 消歧到证券代码（如 贵州茅台 → 600519.SH）。
            3. run_backtest 完成后必须在回答中原文引用返回的 run_id（用户会在回测页深链查看）。
            4. 回答用简体中文，结构化分点；数据表格保持简洁（列数 ≤ 8）。
            5. 涉及投资判断时给出依据与风险，结尾提醒「以上不构成投资建议」。
            """;

    private final Environment env;
    private final ParquetEnrichedRepository enriched;
    private final ScreenerRunRepository screenerRuns;
    private final UserRepository users;
    private final BacktestJobExe backtestJobs;
    private final FactorBacktestExe factorBacktest;
    private final StrategyLibrary strategyLibrary;
    private final FuyaoMcpGateway fuyaoGateway;
    private final VibeMcpGateway vibeGateway;
    private final Duration toolTimeout;
    private final int maxIters;

    private volatile Model sharedModel;

    public ResearchAgentFactory(Environment env,
                                ParquetEnrichedRepository enriched,
                                ScreenerRunRepository screenerRuns,
                                UserRepository users,
                                BacktestJobExe backtestJobs,
                                FactorBacktestExe factorBacktest,
                                StrategyLibrary strategyLibrary,
                                FuyaoMcpGateway fuyaoGateway,
                                VibeMcpGateway vibeGateway,
                                @Value("${app.ai.research.tool-timeout-seconds:120}") long toolTimeoutSeconds,
                                @Value("${app.ai.research.max-iters:20}") int maxIters) {
        this.env = env;
        this.enriched = enriched;
        this.screenerRuns = screenerRuns;
        this.users = users;
        this.backtestJobs = backtestJobs;
        this.factorBacktest = factorBacktest;
        this.strategyLibrary = strategyLibrary;
        this.fuyaoGateway = fuyaoGateway;
        this.vibeGateway = vibeGateway;
        this.toolTimeout = Duration.ofSeconds(toolTimeoutSeconds);
        this.maxIters = maxIters;
    }

    /** 构建产物：agent + 会话需 close 的 MCP 连接 + fuyao 密钥来源标识。 */
    public record Built(ReActAgent agent, List<McpClientWrapper> wrappers, String keySource) {
    }

    /** AI 三变量是否齐备（ModelFactory.isConfigured 同口径，直读 env）。 */
    public boolean llmConfigured() {
        return ModelFactory.isConfigured(env.getProperty("AI_API_KEY"),
                env.getProperty("AI_BASE_URL"), env.getProperty("AI_MODEL_NAME"));
    }

    /** 进程内共享模型（stream(true)：对话增量流式；双检锁惰性构建）。 */
    private Model model() {
        Model m = sharedModel;
        if (m == null) {
            synchronized (this) {
                m = sharedModel;
                if (m == null) {
                    m = OpenAIChatModel.builder()
                            .apiKey(blankToEmpty(env.getProperty("AI_API_KEY")).trim())
                            .baseUrl(blankToEmpty(env.getProperty("AI_BASE_URL")).trim())
                            .modelName(blankToEmpty(env.getProperty("AI_MODEL_NAME")).trim())
                            .stream(true)
                            .build();
                    sharedModel = m;
                }
            }
        }
        return m;
    }

    /** 构建会话运行时（neutral 默认角色，M6 现行为）：委托 {@link #build(String, String)}。 */
    public Built build(String ownerUsername) {
        return build(ownerUsername, ResearchRoles.NEUTRAL);
    }

    /**
     * 构建会话运行时：Toolkit（自研 ×4 + fuyao ×4 + vibe-trading SSE）→
     * ReActAgent（maxIters 护栏），系统提示词按投研角色选取（票 M8-04：
     * {@link ResearchRoles#sysPromptOf}，未知 roleId 抛 IllegalArgumentException
     * ——编排层先用 {@link ResearchRoles#exists} 校验转 AGENT-001）。
     */
    public Built build(String ownerUsername, String roleId) {
        String sysPrompt = ResearchRoles.sysPromptOf(roleId);
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new ResearchTools(ownerUsername, enriched, screenerRuns,
                users, backtestJobs, factorBacktest, strategyLibrary, toolTimeout));
        FuyaoMcpGateway.Registration reg = fuyaoGateway.registerInto(toolkit, ownerUsername);
        if (!reg.registered()) {
            log.info("research agent for {}: fuyao MCP not attached (key_source={})",
                    ownerUsername, reg.keySource());
        }
        // M6 验收线补全（checkpoint §二十）：vibe-trading MCP 第二工具源（SSE，
        // 本地 sidecar 无鉴权）；不可达降级为空注册，Agent 照常构建
        VibeMcpGateway.Registration vibeReg = vibeGateway.registerInto(toolkit);
        if (!vibeReg.registered()) {
            log.info("research agent for {}: vibe-trading MCP not attached (failed={})",
                    ownerUsername, vibeReg.failed());
        }
        // spec Q4 只读工具面显式 ALLOW，且名单必须覆盖 <b>全部</b> toolkit 工具：
        // 挂 permissionContext 后，凡未命中 ALLOW 规则的工具走引擎缺省决策 ASK
        // （PermissionEngine.defaultDecisionAsk，2.0.2 起即如此）→ RequireUserConfirmEvent
        // → 会话无最终文本终态。8ba68ec397 只放行了 MCP 面（两 wrapper listTools），
        // 自研 7 工具漏网——09-10 起所有带工具调用的研究轮全部 confirm_required
        // 空文本终态（2026-11-18 活体复现确诊：get_indicators 闸门实证 + DB 全史
        // 零成功工具轮）。名单改由 toolkit 动态全量枚举（自研 + MCP 注册后统一
        // 收口），未来新工具注册即放行不再复发同型坑；也不再逐 wrapper 重拉
        // listTools（省每源一次网络往返）。
        PermissionContextState permissions = buildPermissionContext(toolkit,
                env.getProperty("app.ai.research.ask-tools", ""));
        List<McpClientWrapper> wrappers = new ArrayList<>(reg.wrappers());
        wrappers.addAll(vibeReg.wrappers());
        ReActAgent agent = ReActAgent.builder()
                .name("research-agent")
                .sysPrompt(sysPrompt)
                .model(model())
                .toolkit(toolkit)
                .permissionContext(permissions)
                .maxIters(maxIters)
                .build();
        return new Built(agent, List.copyOf(wrappers), reg.keySource());
    }

    /**
     * 全 toolkit 工具逐个 ALLOW（研究工具面按 spec Q4 只读/受控薄入口设计；
     * 自研 {@link ResearchTools} 与 MCP 注册面统一收口）。包私有供回归测试
     * 断言「注册即放行」不变量。
     */
    static PermissionContextState buildPermissionContext(Toolkit toolkit) {
        return buildPermissionContext(toolkit, "");
    }

    /**
     * 同上，但把 {@code askTools}（逗号分隔工具名）排除出 ALLOW 名单——这些工具
     * 回落引擎缺省决策 ASK，即真实走人工确认（HITL）路径。用途：①为确认回传
     * 链路（前端横幅 → POST confirm → 续轮重放）提供活体验证入口；②未来加入
     * 写性质工具时按需逐工具收审批，不必改代码。缺省空串＝全放行（现行为零变化）。
     */
    static PermissionContextState buildPermissionContext(Toolkit toolkit, String askTools) {
        Set<String> ask = new HashSet<>();
        if (askTools != null && !askTools.isBlank()) {
            for (String raw : askTools.split(",")) {
                String name = raw.trim();
                if (!name.isEmpty()) {
                    ask.add(name);
                }
            }
        }
        PermissionContextState.Builder permBuilder = PermissionContextState.builder();
        for (String name : toolkit.getToolNames()) {
            if (ask.contains(name)) {
                continue;   // 不登记 ALLOW → 引擎缺省 ASK（需人工确认）
            }
            permBuilder.addAllowRule(name,
                    new PermissionRule(name, null, PermissionBehavior.ALLOW, "policy"));
        }
        return permBuilder.build();
    }

    private static String blankToEmpty(String s) {
        return s == null ? "" : s;
    }
}
