package com.cosine.stock.app.ai.research;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 投研角色库静态面（票 M8-04）：六 id 枚举、未知 id 拒绝、neutral = M6 SYS_PROMPT
 * 原文（稳定性锚——该断言冻结角色库与现行默认 prompt 的等价性）、非 neutral 角色
 * prompt 携带共享「数据工具规范段」特征词（hithink-finance 规范移植：批量/代码后缀/
 * 时间参数）与 §10.8 风险尾句、人格段立场词可区分。
 */
class ResearchRolesTest {

    private static final Set<String> SIX_IDS =
            Set.of("neutral", "value", "momentum", "risk", "industry", "macro");

    @Test
    void sixRoleIdsExist() {
        assertThat(ResearchRoles.ids()).containsExactlyInAnyOrderElementsOf(SIX_IDS);
        assertThat(ResearchRoles.ids()).allSatisfy(id ->
                assertThat(ResearchRoles.exists(id)).isTrue());
    }

    @Test
    void unknownRoleRejected() {
        assertThat(ResearchRoles.exists("trader")).isFalse();
        assertThat(ResearchRoles.exists(null)).isFalse();
        assertThatThrownBy(() -> ResearchRoles.sysPromptOf("trader"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("trader");
        assertThatThrownBy(() -> ResearchRoles.sysPromptOf(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void neutralMatchesFactorySysPromptVerbatim() {
        assertThat(ResearchRoles.sysPromptOf("neutral"))
                .isEqualTo(ResearchAgentFactory.SYS_PROMPT);
    }

    @Test
    void nonNeutralRolesCarryDataDisciplineAndDisclaimer() {
        // neutral = SYS_PROMPT 原文（上例冻结，无数据规范段）——规范段断言只覆盖新增五角色
        for (String id : new String[]{"value", "momentum", "risk", "industry", "macro"}) {
            String prompt = ResearchRoles.sysPromptOf(id);
            assertThat(prompt).as("role %s 规范段-批量优先", id).contains("批量");
            assertThat(prompt).as("role %s 规范段-代码后缀", id).contains("600519.SH");
            assertThat(prompt).as("role %s 规范段-时间参数", id).contains("yyyy-MM-dd");
            assertThat(prompt).as("role %s 规范段-缺失如实", id).contains("缺失");
            assertThat(prompt).as("role %s 风险尾句", id).contains("以上不构成投资建议");
            assertThat(prompt).as("role %s 通用工具面", id).contains("run_backtest");
        }
    }

    @Test
    void personaSectionsDifferentiateRoles() {
        assertThat(ResearchRoles.sysPromptOf("value")).contains("安全边际");
        assertThat(ResearchRoles.sysPromptOf("momentum")).contains("止损");
        assertThat(ResearchRoles.sysPromptOf("risk")).contains("仓位");
        assertThat(ResearchRoles.sysPromptOf("industry")).contains("产业链");
        assertThat(ResearchRoles.sysPromptOf("macro")).contains("汇率");
    }
}
