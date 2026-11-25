package com.cosine.stock.app.strategy;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.signal.SignalAiDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AI 迭代器有界闭环编排（checkpoint §二十三；上游 ai_iterator.py
 * AIStrategyIterator.iterate 轮次语义逐条断言）：生成 v1 → 草稿落盘 →
 * 每轮「改动前基线证据 → 诊断 → 改进/收敛/校验失败」三分支 → 耗尽补测末行。
 * 生成/诊断经脚本化子类出队，证据回测经脚本化子类（配额/数据面不进单测）；
 * 草稿落盘走真实 CustomSignalLibrary（@TempDir 布局实证）。
 */
class StrategyAiIterateExeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long USER = 7L;

    // ------------------------------------------------- 脚本化依赖

    /** 生成/诊断脚本：逐轮出队（Definition / IterationProposal / RuntimeException）。 */
    private static final class ScriptedGenerate extends SignalGenerateExe {

        final Queue<Object> answers = new ArrayDeque<>();
        final List<String> evidenceTexts = new ArrayList<>();

        ScriptedGenerate() {
            super(null, new ModelFactory(), "k", "http://b", "m");
        }

        void offer(Object answer) {
            answers.add(answer);
        }

        @Override
        public SignalAiDefinition.Definition generateDefinition(String description,
                                                                String direction, String rules) {
            return nextDefinition();
        }

        @Override
        public IterationProposal diagnose(String direction, String originalRequirement,
                                          String currentJson, String evidenceText) {
            evidenceTexts.add(evidenceText);
            return nextProposal();
        }

        SignalAiDefinition.Definition nextDefinition() {
            return (SignalAiDefinition.Definition) next();
        }

        IterationProposal nextProposal() {
            return (IterationProposal) next();
        }

        private Object next() {
            Object answer = answers.poll();
            if (answer instanceof RuntimeException e) {
                throw e;
            }
            if (answer == null) {
                throw new IllegalStateException("脚本答案耗尽");
            }
            return answer;
        }
    }

    /** 证据回测脚本：记录 entryId、逐次出队（payload / RuntimeException）。 */
    private static final class ScriptedBacktest extends BacktestJobExe {

        final List<String> entryIds = new ArrayList<>();
        final Queue<Object> answers = new ArrayDeque<>();

        ScriptedBacktest() {
            super(null, null, null, null, null, null, null, null, null, null, null,
                    null, null);   // M142：+ extContext / extFilters
        }

        void offer(Object answer) {
            answers.add(answer);
        }

        @Override
        public Map<String, Object> runIterateEvidence(String entryId) {
            entryIds.add(entryId);
            Object answer = answers.poll();
            if (answer instanceof RuntimeException e) {
                throw e;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) answer;
            return payload;
        }
    }

    private final UserContextResolver users = new UserContextResolver(null) {
        @Override
        public long currentUserId() {
            return USER;
        }
    };

    @TempDir
    Path tempDir;

    // ------------------------------------------------- 用例

    @Test
    void invalidRoundsRejectedBeforeAnyCall() {
        ScriptedGenerate generate = new ScriptedGenerate();
        StrategyAiIterateExe exe = new StrategyAiIterateExe(generate,
                new CustomSignalLibrary(tempDir.toString()),
                new ScriptedBacktest(), users);
        for (Integer rounds : new Integer[]{0, -1, 11, 100}) {
            assertThatThrownBy(() -> exe.iterate("n", "d", "long", "r", rounds))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("无效轮次");
        }
        assertThat(generate.answers).isEmpty();   // 校验闸先于任何 AI/回测调用
    }

    @Test
    void generationFailureFailsWithPreciseReason() {
        ScriptedGenerate generate = new ScriptedGenerate();
        generate.offer(new IllegalArgumentException("AI 未返回任何条件 conditions"));
        StrategyAiIterateExe exe = new StrategyAiIterateExe(generate,
                new CustomSignalLibrary(tempDir.toString()),
                new ScriptedBacktest(), users);
        assertThatThrownBy(() -> exe.iterate("n", "d", "long", "r", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("初始策略生成失败")
                .hasMessageContaining("AI 未返回任何条件 conditions");
    }

    @Test
    void singleRoundConvergesWithoutChange() throws Exception {
        ScriptedGenerate generate = new ScriptedGenerate();
        ScriptedBacktest backtest = new ScriptedBacktest();
        SignalAiDefinition.Definition v1 = def("""
                {"name":"放量上涨","conditions":[
                  {"left":"change_pct","op":">","right":"3","leftDays":0,"rightDays":0}]}
                """);
        generate.offer(v1);
        generate.offer(new SignalGenerateExe.IterationProposal("无改动", v1));
        backtest.offer(Map.of("stats", stats(0.08)));
        StrategyAiIterateExe exe = new StrategyAiIterateExe(generate,
                new CustomSignalLibrary(tempDir.toString()), backtest, users);

        Map<String, Object> result = exe.iterate("放量上涨", "涨跌幅大于3%", "long", null, null);

        assertThat(result.get("draft_strategy_id")).asString().startsWith("ai_");
        assertThat(result.get("draft_strategy_id"))
                .isEqualTo(((Map<?, ?>) result.get("final_meta")).get("id"));
        List<Map<String, Object>> rounds = roundsOf(result);
        assertThat(rounds).hasSize(1);
        assertThat(rounds.get(0).get("round")).isEqualTo(1);
        assertThat(rounds.get(0).get("change_summary")).isEqualTo("无改动, 视为收敛");
        assertThat((Map<String, Object>) rounds.get(0).get("stats")).containsEntry("total_return", 0.08);
        assertThat(rounds.get(0).get("backtest_error")).isNull();
        // final_code = 声明式 JSON 文本（回读等值）
        SignalAiDefinition.Definition finalDef =
                SignalAiDefinition.parseAndValidate(JSON.readValue(
                        (String) result.get("final_code"), Map.class));
        assertThat(finalDef).isEqualTo(v1);
        // 草稿落盘：enabled=false + research_only=true（不自动上线纪律）
        String draftId = (String) result.get("draft_strategy_id");
        assertThat(backtest.entryIds).containsExactly("csg_" + draftId);
        Path file = tempDir.resolve("user_data").resolve("custom_signals")
                .resolve(String.valueOf(USER)).resolve(draftId + ".json");
        Map<String, Object> draft = JSON.readValue(file.toFile(), Map.class);
        assertThat(draft.get("enabled")).isEqualTo(false);
        assertThat(draft.get("research_only")).isEqualTo(true);
        assertThat(draft.get("kind")).isEqualTo("entry");
        assertThat((List<?>) draft.get("conditions")).hasSize(1);
        // final_meta 收敛版不补最终回测轮
        assertThat(((Map<?, ?>) result.get("final_meta")).get("research_only")).isEqualTo(true);
    }

    @Test
    void improvementLoopThenConvergeOverwritesDraft() throws Exception {
        ScriptedGenerate generate = new ScriptedGenerate();
        ScriptedBacktest backtest = new ScriptedBacktest();
        SignalAiDefinition.Definition v1 = def("""
                {"name":"原始","conditions":[
                  {"left":"change_pct","op":">","right":"3","leftDays":0,"rightDays":0}]}
                """);
        SignalAiDefinition.Definition v2 = def("""
                {"name":"收紧","conditions":[
                  {"left":"change_pct","op":">","right":"5","leftDays":0,"rightDays":0},
                  {"left":"volume","op":">","right":"field:volume","leftDays":5,"rightDays":0}]}
                """);
        generate.offer(v1);
        generate.offer(new SignalGenerateExe.IterationProposal("收紧涨幅阈值并叠加量能确认", v2));
        generate.offer(new SignalGenerateExe.IterationProposal("无改动", v2));
        backtest.offer(Map.of("stats", stats(0.05)));
        backtest.offer(Map.of("stats", stats(0.12)));
        StrategyAiIterateExe exe = new StrategyAiIterateExe(generate,
                new CustomSignalLibrary(tempDir.toString()), backtest, users);

        Map<String, Object> result = exe.iterate("原始", "d", "long", null, 4);

        List<Map<String, Object>> rounds = roundsOf(result);
        assertThat(rounds).hasSize(2);   // 收敛版不补「最终版回测」轮
        assertThat(rounds.get(0).get("change_summary")).isEqualTo("收紧涨幅阈值并叠加量能确认");
        assertThat((Map<String, Object>) rounds.get(0).get("stats")).containsEntry("total_return", 0.05);
        assertThat(rounds.get(1).get("change_summary")).isEqualTo("无改动, 视为收敛");
        assertThat((Map<String, Object>) rounds.get(1).get("stats")).containsEntry("total_return", 0.12);
        // 每轮证据都回测同一草稿 id
        String draftId = (String) result.get("draft_strategy_id");
        assertThat(backtest.entryIds).containsExactly("csg_" + draftId, "csg_" + draftId);
        // 草稿覆盖写：盘上是收敛版定义
        Path file = tempDir.resolve("user_data").resolve("custom_signals")
                .resolve(String.valueOf(USER)).resolve(draftId + ".json");
        Map<String, Object> draft = JSON.readValue(file.toFile(), Map.class);
        assertThat((List<?>) draft.get("conditions")).hasSize(2);
        SignalAiDefinition.Definition onDisk =
                SignalAiDefinition.parseAndValidate(draft);
        assertThat(onDisk).isEqualTo(v2);
        // 诊断输入带「改动前基线」证据（证据文本白名单过滤后可读）
        assertThat(generate.evidenceTexts.get(0)).contains("total_return=0.05");
        assertThat(generate.evidenceTexts.get(1)).contains("total_return=0.12");
    }

    @Test
    void invalidImprovedDefinitionStopsWithBaselineEvidence() throws Exception {
        ScriptedGenerate generate = new ScriptedGenerate();
        ScriptedBacktest backtest = new ScriptedBacktest();
        SignalAiDefinition.Definition v1 = def("""
                {"name":"原始","conditions":[
                  {"left":"close","op":">","right":"10","leftDays":0,"rightDays":0}]}
                """);
        generate.offer(v1);
        generate.offer(new IllegalArgumentException("条件数超出上限（最多 8 个），收到 9"));
        backtest.offer(Map.of("stats", stats(0.03)));
        StrategyAiIterateExe exe = new StrategyAiIterateExe(generate,
                new CustomSignalLibrary(tempDir.toString()), backtest, users);

        Map<String, Object> result = exe.iterate("原始", "d", "long", null, 4);

        List<Map<String, Object>> rounds = roundsOf(result);
        assertThat(rounds).hasSize(1);
        assertThat(rounds.get(0).get("change_summary"))
                .isEqualTo("改进版校验失败: 条件数超出上限（最多 8 个），收到 9");
        assertThat(rounds.get(0).get("stats")).isNotNull();   // 基线证据保留
        assertThat(backtest.entryIds).hasSize(1);   // 终止后不补最终版回测（final 已被回测）
        assertThat((String) result.get("final_code")).contains("原始");
    }

    @Test
    void evidenceFailureBecomesBacktestErrorNotAbort() {
        ScriptedGenerate generate = new ScriptedGenerate();
        ScriptedBacktest backtest = new ScriptedBacktest();
        SignalAiDefinition.Definition v1 = def("""
                {"name":"原始","conditions":[
                  {"left":"close","op":">","right":"10","leftDays":0,"rightDays":0}]}
                """);
        generate.offer(v1);
        generate.offer(new SignalGenerateExe.IterationProposal("无改动", v1));
        backtest.offer(new RuntimeException("panel partition missing"));
        StrategyAiIterateExe exe = new StrategyAiIterateExe(generate,
                new CustomSignalLibrary(tempDir.toString()), backtest, users);

        Map<String, Object> result = exe.iterate("原始", "d", "long", null, 2);

        List<Map<String, Object>> rounds = roundsOf(result);
        assertThat(rounds).hasSize(1);
        assertThat(rounds.get(0).get("stats")).isNull();   // 零虚构：无数据不造指标
        assertThat(rounds.get(0).get("backtest_error")).isEqualTo("panelpartitionmissing");
        assertThat(rounds.get(0).get("change_summary")).isEqualTo("定义未变化，迭代停止");
        // 诊断输入如实带失败原因（不掩盖）
        assertThat(generate.evidenceTexts.get(0)).contains("回测失败")
                .contains("panelpartitionmissing");
    }

    @Test
    void finalRoundBacktestAppendedWhenLastRoundChanged() {
        ScriptedGenerate generate = new ScriptedGenerate();
        ScriptedBacktest backtest = new ScriptedBacktest();
        SignalAiDefinition.Definition v1 = def("""
                {"name":"原始","conditions":[
                  {"left":"close","op":">","right":"10","leftDays":0,"rightDays":0}]}
                """);
        SignalAiDefinition.Definition v2 = def("""
                {"name":"改进","conditions":[
                  {"left":"close","op":">","right":"12","leftDays":0,"rightDays":0}]}
                """);
        generate.offer(v1);
        generate.offer(new SignalGenerateExe.IterationProposal("提高阈值", v2));
        backtest.offer(Map.of("stats", stats(0.01)));
        backtest.offer(Map.of("stats", stats(0.09)));
        StrategyAiIterateExe exe = new StrategyAiIterateExe(generate,
                new CustomSignalLibrary(tempDir.toString()), backtest, users);

        Map<String, Object> result = exe.iterate("原始", "d", "long", null, 1);

        // 轮次耗尽且末轮有改动：final 从未被回测 → 补一次最终版回测作末行（上游同语义）
        List<Map<String, Object>> rounds = roundsOf(result);
        assertThat(rounds).hasSize(2);
        assertThat(rounds.get(0).get("change_summary")).isEqualTo("提高阈值");
        assertThat(rounds.get(1).get("round")).isEqualTo(2);
        assertThat(rounds.get(1).get("change_summary")).isEqualTo("最终版回测");
        assertThat((Map<String, Object>) rounds.get(1).get("stats")).containsEntry("total_return", 0.09);
        assertThat(backtest.entryIds).hasSize(2);
        assertThat((String) result.get("final_code")).contains("改进");
    }

    @Test
    void quotaGateAbortsIterationNotSwallowedAsEvidence() {
        ScriptedGenerate generate = new ScriptedGenerate();
        ScriptedBacktest backtest = new ScriptedBacktest();
        generate.offer(def("""
                {"name":"原始","conditions":[
                  {"left":"close","op":">","right":"10","leftDays":0,"rightDays":0}]}
                """));
        backtest.offer(new BizException("BACKTEST-429", "回测配额已用尽"));
        StrategyAiIterateExe exe = new StrategyAiIterateExe(generate,
                new CustomSignalLibrary(tempDir.toString()), backtest, users);
        // 闸面错误如实上抛（429 语义），不降级为 backtest_error 证据
        assertThatThrownBy(() -> exe.iterate("原始", "d", "long", null, 4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("配额");
        assertThat(backtest.entryIds).hasSize(1);
    }

    // ------------------------------------------------- 辅助

    private static SignalAiDefinition.Definition def(String json) {
        try {
            return SignalAiDefinition.parseAndValidate(JSON.readValue(json, Map.class));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> stats(double totalReturn) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total_return", totalReturn);
        m.put("max_drawdown", 0.1);
        m.put("sharpe", 1.2);
        m.put("win_rate", 0.55);
        m.put("n_trades", 9);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> roundsOf(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("rounds");
    }
}
