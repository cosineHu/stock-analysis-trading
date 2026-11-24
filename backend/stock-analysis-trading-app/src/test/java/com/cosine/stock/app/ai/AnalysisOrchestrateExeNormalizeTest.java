package com.cosine.stock.app.ai;

import java.util.LinkedHashMap;
import java.util.Map;

import io.agentscope.core.util.JsonUtils;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M136：decision 结构化输出的 <b>dashboard 拍平归一化</b>。
 *
 * <p>缺陷背景：换商 magpie（trae-cn deepseek-v4.1-flash-max）后，ReportScheduler 的
 * 盘前/午盘报告生成持续失败——模型把 {@code dashboard} 四段拍平到顶层（intelligence /
 * core_conclusion / battle_plan / data_perspective 无包裹层），Jackson 报
 * {@code Missing required creator property 'dashboard'}；DeepSeek 官方从未触发。
 * 四专家单层 record 绑定全部正常，只有这一层嵌套漂移——典型提供方差异。
 *
 * <p>修复：{@link AnalysisOrchestrateExe#normalizeFlattenedDashboard(Map)} 在绑定失败时
 * 回卷嵌套、经 agentscope 同一 JsonCodec 重绑。本测试锁定归一化的四条行为 +
 * 「归一化后的 map 能真正绑定成 AnalysisReport」（线键直连断言，防回归）。
 */
class AnalysisOrchestrateExeNormalizeTest {

    @Test
    void flattensBackIntoDashboardAndStripsTopLevelKeys() {
        // magpie 实测形态：四段线键直接落顶层（其余顶层键必须原样保留）
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("tradeDate", "2026-11-24");
        raw.put("period", "盘前");
        raw.put("summary", "中性偏多，观望。");
        raw.put("signalDistribution", Map.of("buy", "technical", "watch", "intel,risk", "sell", "无"));
        raw.put("intelligence", "情报面汇总文本");
        raw.put("core_conclusion", "核心结论文本");
        raw.put("battle_plan", "作战计划文本");
        raw.put("data_perspective", "数据视角文本");
        raw.put("signal", Map.of("score", 55, "action", "watch"));

        Map<String, Object> normalized = AnalysisOrchestrateExe.normalizeFlattenedDashboard(raw);

        assertThat(normalized).isNotSameAs(raw);
        @SuppressWarnings("unchecked")
        Map<String, Object> dashboard = (Map<String, Object>) normalized.get("dashboard");
        assertThat(dashboard).containsKeys("intelligence", "core_conclusion", "battle_plan", "data_perspective");
        assertThat(dashboard.get("core_conclusion")).isEqualTo("核心结论文本");
        // 四段键不得再留在顶层（未知键处理依 provider codec 配置，别赌）
        assertThat(normalized).doesNotContainKeys("intelligence", "core_conclusion", "battle_plan", "data_perspective");
        assertThat(normalized).containsEntry("tradeDate", "2026-11-24").containsKey("signal");
    }

    @Test
    void camelCaseAliasesCollapseToWireKeys() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("tradeDate", "2026-11-24");
        raw.put("period", "盘后");
        raw.put("summary", "s");
        raw.put("intelligence", "a");
        raw.put("coreConclusion", "b");   // camelCase 漂移形态
        raw.put("battlePlan", "c");
        raw.put("dataPerspective", "d");

        Map<String, Object> normalized = AnalysisOrchestrateExe.normalizeFlattenedDashboard(raw);

        @SuppressWarnings("unchecked")
        Map<String, Object> dashboard = (Map<String, Object>) normalized.get("dashboard");
        assertThat(dashboard).containsEntry("core_conclusion", "b")
                .containsEntry("battle_plan", "c")
                .containsEntry("data_perspective", "d")
                .containsEntry("intelligence", "a");
        assertThat(normalized).doesNotContainKeys("coreConclusion", "battlePlan", "dataPerspective");
    }

    @Test
    void alreadyNestedMapIsReturnedAsIs() {
        Map<String, Object> raw = Map.of("tradeDate", "2026-11-24", "dashboard",
                Map.of("intelligence", "a", "core_conclusion", "b", "battle_plan", "c", "data_perspective", "d"));
        assertThat(AnalysisOrchestrateExe.normalizeFlattenedDashboard(raw)).isSameAs(raw);
    }

    @Test
    void unrelatedShapeIsReturnedAsIs() {
        // 非 dashboard 缺失的绑定失败（如 signalDistribution 缺键）——归一化必须无效，
        // 调用方据引用相等透传「原始」异常，不得吞掉真实诊断
        Map<String, Object> raw = Map.of("tradeDate", "2026-11-24", "period", "盘前", "summary", "s");
        assertThat(AnalysisOrchestrateExe.normalizeFlattenedDashboard(raw)).isSameAs(raw);
        assertThat(AnalysisOrchestrateExe.normalizeFlattenedDashboard(null)).isNull();
    }

    @Test
    void normalizedMapActuallyBindsThroughAgentscopeCodec() {
        // 端到端锁：归一化产物经 agentscope 同一 JsonCodec 绑定成 AnalysisReport——
        // 与 AnalysisOrchestrateExe.toWireReport 修复路径逐字一致
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("tradeDate", "2026-11-24");
        raw.put("period", "午盘");
        raw.put("summary", "观望。");
        raw.put("signalDistribution", Map.of("buy", "无", "watch", "technical", "sell", "无"));
        raw.put("intelligence", "i");
        raw.put("core_conclusion", "c");
        raw.put("battle_plan", "p");
        raw.put("data_perspective", "d");

        AnalysisReport bound = JsonUtils.getJsonCodec()
                .convertValue(AnalysisOrchestrateExe.normalizeFlattenedDashboard(raw), AnalysisReport.class);

        assertThat(bound.tradeDate()).isEqualTo("2026-11-24");
        assertThat(bound.dashboard().coreConclusion()).isEqualTo("c");
        assertThat(bound.dashboard().battlePlan()).isEqualTo("p");
        assertThat(bound.signalDistribution().watch()).isEqualTo("technical");
    }

    @Test
    void nestedSegmentObjectsAreJsonStringifiedAndBind() throws Exception {
        // magpie 第二次实测形态：四段顶层 + 段值为 DSA 原生嵌套对象（非字符串）。
        // Dashboard 是字符串段——嵌套值 JSON 序列化保真（信息不丢、不造数）
        Map<String, Object> intelligence = new LinkedHashMap<>();
        intelligence.put("summary", "情报面整体温和");
        intelligence.put("highlights", java.util.List.of("资金面温和", "情绪偏暖"));
        intelligence.put("riskAlerts", java.util.List.of("追高易受反复"));
        Map<String, Object> battlePlan = new LinkedHashMap<>();
        battlePlan.put("keyLevels", "回踩 5 日线");
        battlePlan.put("entry", "（缺失）");
        battlePlan.put("positionSizing", "轻仓或空仓等待");
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("tradeDate", "2026-11-24");
        raw.put("period", "盘前");
        raw.put("summary", "s");
        raw.put("signalDistribution", Map.of("buy", "无", "watch", "technical", "sell", "无"));
        raw.put("intelligence", intelligence);
        raw.put("core_conclusion", "方向中性偏多但无确认信号，建议观望。");
        raw.put("battle_plan", battlePlan);
        raw.put("data_perspective", Map.of("trend", "多头排列", "note", "定性为主"));

        Map<String, Object> normalized = AnalysisOrchestrateExe.normalizeFlattenedDashboard(raw);

        AnalysisReport bound = JsonUtils.getJsonCodec().convertValue(normalized, AnalysisReport.class);
        assertThat(bound.dashboard().intelligence()).contains("情报面整体温和").contains("追高易受反复");
        assertThat(bound.dashboard().coreConclusion()).isEqualTo("方向中性偏多但无确认信号，建议观望。");
        assertThat(bound.dashboard().battlePlan()).contains("回踩 5 日线").contains("轻仓或空仓等待");
        assertThat(bound.dashboard().dataPerspective()).contains("多头排列");
        // 序列化产物是合法 JSON（可被任意 Jackson 反解回原结构——保真而非降级文本）
        @SuppressWarnings("unchecked")
        Map<String, Object> roundTrip = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                bound.dashboard().battlePlan(),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        assertThat(roundTrip.get("keyLevels")).isEqualTo("回踩 5 日线");
    }
}
