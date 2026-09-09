package com.cosine.stock.app.ai.expert;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M5-02 ①：prompt 资产常量非空 + DSA 结构关键词断言（纯 JVM，零 LLM）。
 * 「信息段结构对齐 DSA」（数据段→视角指令→输出要求）以常量节标题锁定，
 * 防止后续改动破坏移植语义（来源登记见 {@link ExpertPromptAssets} 类注释）。
 */
class ExpertPromptAssetsTest {

    @Test
    void fivePromptAssetsAreNonBlank() {
        assertThat(ExpertPromptAssets.TECHNICAL_SYSPROMPT).isNotBlank();
        assertThat(ExpertPromptAssets.INTEL_SYSPROMPT).isNotBlank();
        assertThat(ExpertPromptAssets.RISK_SYSPROMPT).isNotBlank();
        assertThat(ExpertPromptAssets.SPECIALIST_SYSPROMPT).isNotBlank();
        assertThat(ExpertPromptAssets.DECISION_SYSPROMPT).isNotBlank();
    }

    @Test
    void fourExpertsCarryDsaInformationStructure() {
        // DSA 信息段结构：数据段约定 → 视角指令 → 数据限制 → 输出要求（各专家段齐备）
        for (String prompt : new String[]{
                ExpertPromptAssets.TECHNICAL_SYSPROMPT,
                ExpertPromptAssets.INTEL_SYSPROMPT,
                ExpertPromptAssets.RISK_SYSPROMPT,
                ExpertPromptAssets.SPECIALIST_SYSPROMPT}) {
            assertThat(prompt).contains("## 数据段约定")
                    .contains("## 视角指令")
                    .contains("## 数据限制")
                    .contains("## 输出要求")
                    // DSA analysis_context_pack 缺失语义：占位如实标注 + 缺失≠利好利空
                    .contains("（缺失）")
                    .contains("不得把缺失本身解读为利好或利空")
                    // DSA 安全规则：只用给定数据，不编造
                    .contains("禁止编造")
                    // 票 01 结构化出口：六线字段约束
                    .contains("dataCoverage");
        }
    }

    @Test
    void technicalPromptCarriesDsaTechnicalWorkflow() {
        // DSA technical_agent.py workflow：趋势/均线排列/量价/支撑压力位
        assertThat(ExpertPromptAssets.TECHNICAL_SYSPROMPT)
                .contains("均线")
                .contains("量价")
                .contains("支撑")
                .contains("expertId 固定 technical");
    }

    @Test
    void intelPromptCarriesDsaIntelChecklist() {
        // DSA intel_agent.py：舆情/催化/风险事件（减持/预亏/监管/解禁）+ 情绪研判
        assertThat(ExpertPromptAssets.INTEL_SYSPROMPT)
                .contains("舆情")
                .contains("催化")
                .contains("减持")
                .contains("解禁")
                .contains("expertId 固定 intel");
    }

    @Test
    void riskPromptCarriesDsaMandatoryRiskChecks() {
        // DSA risk_agent.py 强制风险检查单 + severity 三级
        assertThat(ExpertPromptAssets.RISK_SYSPROMPT)
                .contains("减持")
                .contains("预亏")
                .contains("监管")
                .contains("解禁")
                .contains("估值")
                .contains("expertId 固定 risk");
    }

    @Test
    void specialistPromptCarriesStrategySignalSemantics() {
        // DSA SkillAgent 层：信号清单/共振/无触发如实说明（信号数据面由 ExpertInputPack.specialist 注入）
        assertThat(ExpertPromptAssets.SPECIALIST_SYSPROMPT)
                .contains("策略触发信号")
                .contains("共振")
                .contains("当日无策略触发")
                .contains("expertId 固定 specialist");
    }

    @Test
    void decisionPromptCarriesDsaDashboardFourSegmentsAndDisagreement() {
        // DSA report_schema.py dashboard 四段 + decision 核心原则（风险优先/行动护栏/分歧显式化）
        assertThat(ExpertPromptAssets.DECISION_SYSPROMPT)
                .contains("intelligence")
                .contains("core_conclusion")
                .contains("battle_plan")
                .contains("data_perspective")
                .contains("signalDistribution")
                .contains("分歧点")
                .contains("buy 与 sell 之间直接反转")
                .contains("风险是否决项");
    }
}
