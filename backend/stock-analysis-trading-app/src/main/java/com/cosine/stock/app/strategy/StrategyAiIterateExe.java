package com.cosine.stock.app.strategy;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.signal.SignalAiDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * AI 策略迭代器（checkpoint §二十三；上游 app/strategy/ai_iterator.py
 * {@code AIStrategyIterator} 有界闭环直移适配）——「生成→回测证据→诊断→修改」，
 * 只自动化生成—诊断—修改：回测只读、轮次有上限、产物 ai_{8hex} 草稿落信号库
 * （enabled=false + research_only=true，不自动上线——上游 #255 发布闸纪律），
 * 最终由人拍板。
 *
 * <p><b>架构适配（声明式迭代对象）</b>：上游迭代 Python 策略源码（工具循环里
 * 模型自己调 run_backtest）；本仓无 Python 执行面——迭代对象是声明式信号定义
 * （SignalAiDefinition 白名单族），验证步走 csg_ 求值面真回测（§二十一物化，
 * 单 entry 全市场面板），rounds 证据即前端四列统计表（AiIterateRound.stats：
 * total_return/max_drawdown/sharpe/win_rate）。收敛判据 = 改进版与当前定义
 * 归一化相等（上游代码文本 strip 相等同语义）。
 *
 * <p>轮次语义逐条镜像上游：每轮先回测「改动前」的当前定义拿基线证据；改进版
 * 校验失败 → 记轮次证据终止（final 已被本轮回测）；定义未变化 → 收敛终止；
 * 改动生效 → 覆盖草稿、下一轮；循环耗尽且末轮有改动 → 补一次最终版回测作末行
 * 证据。AI 配置闸（AI-001）与配额闸（429）如实上抛——闸面错误不是回测证据。
 */
@Component
public class StrategyAiIterateExe {

    /** 缺省轮次（上游 AIStrategyIterator max_rounds=4 同源）。 */
    static final int DEFAULT_MAX_ROUNDS = 4;
    /** 轮次上限（防御闸——上游请求模型直传无闸，本仓 fail-closed）。 */
    static final int MAX_ROUNDS_LIMIT = 10;

    /** 回测指标回传 LLM 的键白名单（上游 _BACKTEST_STATS_KEYS 逐字——控 token）。 */
    private static final Set<String> EVIDENCE_KEYS = Set.of(
            "total_return", "annual_return", "max_drawdown", "sharpe", "sortino",
            "calmar", "win_rate", "profit_factor", "n_trades", "avg_pnl");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SignalGenerateExe signalGenerate;
    private final CustomSignalLibrary signalLibrary;
    private final BacktestJobExe backtest;
    private final UserContextResolver users;

    public StrategyAiIterateExe(SignalGenerateExe signalGenerate,
                                CustomSignalLibrary signalLibrary,
                                BacktestJobExe backtest,
                                UserContextResolver users) {
        this.signalGenerate = signalGenerate;
        this.signalLibrary = signalLibrary;
        this.backtest = backtest;
        this.users = users;
    }

    /**
     * 有界迭代：返回 {draft_strategy_id, rounds, final_code, final_meta}
     * （上游 iterate 返回形状逐键对齐；final_code = 声明式 JSON 文本）。
     */
    public Map<String, Object> iterate(String name, String description, String direction,
                                       String rules, Integer maxRounds) {
        int rounds = maxRounds == null ? DEFAULT_MAX_ROUNDS : maxRounds;
        if (rounds < 1 || rounds > MAX_ROUNDS_LIMIT) {
            throw new BizException("STRATEGY-002",
                    "无效轮次: " + rounds + "（须为 1-" + MAX_ROUNDS_LIMIT + "）");
        }
        // 生成 v1（生成失败如实 400——上游 ValueError("初始策略生成失败") 同语义，
        // 不降级为无证据产物）
        SignalAiDefinition.Definition current;
        try {
            current = signalGenerate.generateDefinition(description, direction, rules);
        } catch (IllegalArgumentException e) {
            throw new BizException("STRATEGY-002", "初始策略生成失败: " + e.getMessage());
        }
        long userId = users.currentUserId();   // 请求线程固化（草稿库按 userId 隔离）
        String draftId = allocateDraftId(userId);
        signalLibrary.saveDraft(userId, draftId, current, description);

        List<Map<String, Object>> roundsOut = new ArrayList<>();
        boolean finalBacktested = false;
        for (int round = 1; round <= rounds; round++) {
            Map<String, Object> evidence = evidence(userId, draftId);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("round", round);
            row.put("stats", evidence.get("stats"));
            row.put("backtest_error", evidence.get("backtest_error"));
            SignalGenerateExe.IterationProposal proposal;
            try {
                proposal = signalGenerate.diagnose(direction,
                        requirementText(name, description, rules),
                        definitionJson(current), evidenceText(evidence));
            } catch (IllegalArgumentException e) {
                row.put("change_summary", "改进版校验失败: " + e.getMessage());
                roundsOut.add(row);
                finalBacktested = true;   // final 仍是 current，已被本轮回测
                break;
            }
            if (proposal.definition().equals(current)) {
                row.put("change_summary", evidence.get("backtest_error") != null
                        ? "定义未变化，迭代停止" : "无改动, 视为收敛");
                roundsOut.add(row);
                finalBacktested = true;   // 当前定义已有本轮回测证据
                break;
            }
            current = proposal.definition();
            signalLibrary.saveDraft(userId, draftId, current, description);
            row.put("change_summary", proposal.changeSummary().isBlank()
                    ? "已应用改进版" : proposal.changeSummary());
            roundsOut.add(row);
            finalBacktested = false;   // 新的 final 尚未回测
        }

        // 循环耗尽且末轮是改进版：final 从未被回测，补一次作为末行证据（上游同语义）
        if (!finalBacktested) {
            Map<String, Object> evidence = evidence(userId, draftId);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("round", roundsOut.size() + 1);
            row.put("stats", evidence.get("stats"));
            row.put("backtest_error", evidence.get("backtest_error"));
            row.put("change_summary", "最终版回测");
            roundsOut.add(row);
        }
        return result(draftId, roundsOut, current, name, description);
    }

    // ── 内部：证据 / 草稿 id / 文本面 ────────────────────────────────

    /**
     * 证据回测（异常 → backtest_error 证据形态不中断迭代——上游 _run_backtest
     * catch 同语义）；闸面错误（配额 429 等 BizException）如实上抛。
     * stats 缺席/空 → backtest_error「回测未返回可用指标」（零虚构：无数据
     * 不造指标）。
     */
    private Map<String, Object> evidence(long userId, String draftId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stats", null);
        row.put("backtest_error", null);
        try {
            Map<String, Object> payload = backtest.runIterateEvidence("csg_" + draftId);
            Object stats = payload.get("stats");
            if (stats instanceof Map<?, ?> m && !m.isEmpty()) {
                row.put("stats", stats);
            } else {
                row.put("backtest_error", "回测未返回可用指标");
            }
        } catch (BizException e) {
            throw e;
        } catch (RuntimeException e) {
            row.put("backtest_error", SafeEcho.sanitize(
                    e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        return row;
    }

    /** 草稿 id 分配（ai_{8hex}，占用重试——上游 _alloc_draft_id 同语义）。 */
    private String allocateDraftId(long userId) {
        while (true) {
            String id = "ai_" + UUID.randomUUID().toString()
                    .replace("-", "").substring(0, 8);
            if (!signalLibrary.exists(userId, id)) {
                return id;
            }
        }
    }

    /** 原始需求文本（上游 prompt 复述同构：name/description/rules 拼装）。 */
    private static String requirementText(String name, String description, String rules) {
        StringBuilder sb = new StringBuilder();
        if (name != null && !name.isBlank()) {
            sb.append("策略名称：").append(name.strip()).append('\n');
        }
        if (description != null && !description.isBlank()) {
            sb.append("策略描述：").append(description.strip()).append('\n');
        }
        if (rules != null && !rules.isBlank()) {
            sb.append("策略规则：\n").append(rules.strip()).append('\n');
        }
        return sb.toString();
    }

    /** 证据文本：指标白名单过滤（控 token）或失败原因（诊断依据必须真实）。 */
    private static String evidenceText(Map<String, Object> evidence) {
        Object error = evidence.get("backtest_error");
        if (error != null) {
            return "回测失败: " + error;
        }
        StringBuilder sb = new StringBuilder();
        if (evidence.get("stats") instanceof Map<?, ?> stats) {
            for (String key : EVIDENCE_KEYS) {
                Object value = stats.get(key);
                if (value != null) {
                    sb.append(sb.isEmpty() ? "" : ", ").append(key).append("=").append(value);
                }
            }
        }
        return sb.isEmpty() ? "无可用指标" : sb.toString();
    }

    /** 定义 → JSON 文本（final_code / 诊断输入同一形状，pretty 便于编辑器阅读）。 */
    private static String definitionJson(SignalAiDefinition.Definition definition) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", definition.name());
            body.put("conditions", definition.conditionsAsMaps());
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalStateException("definition serialize failed", e);
        }
    }

    /** 返回负载（draft_strategy_id/rounds/final_code/final_meta 逐键上游对齐）。 */
    private static Map<String, Object> result(String draftId,
                                              List<Map<String, Object>> rounds,
                                              SignalAiDefinition.Definition current,
                                              String name, String description) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_strategy_id", draftId);
        out.put("rounds", rounds);
        out.put("final_code", definitionJson(current));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("id", draftId);
        meta.put("name", name != null && !name.isBlank() ? name.strip() : current.name());
        meta.put("kind", "entry");
        meta.put("enabled", false);
        meta.put("research_only", true);
        if (description != null && !description.isBlank()) {
            meta.put("description", description.strip());
        }
        out.put("final_meta", meta);
        return out;
    }
}
