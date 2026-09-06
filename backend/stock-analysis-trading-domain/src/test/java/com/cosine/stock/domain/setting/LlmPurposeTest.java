package com.cosine.stock.domain.setting;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.LlmErrors;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票16：用途枚举 —— 四个用途 + 非法值拒绝。
 */
class LlmPurposeTest {

    @Test
    void parsesAllFourPurposes() {
        assertThat(LlmPurpose.from("REPORT")).isEqualTo(LlmPurpose.REPORT);
        assertThat(LlmPurpose.from("expert_analysis")).isEqualTo(LlmPurpose.EXPERT_ANALYSIS);
        assertThat(LlmPurpose.from("research_agent")).isEqualTo(LlmPurpose.RESEARCH_AGENT);
        assertThat(LlmPurpose.from(" default ")).isEqualTo(LlmPurpose.DEFAULT);
        assertThat(LlmPurpose.values()).hasSize(4);
    }

    @Test
    void rejectsUnknownPurpose() {
        assertThatThrownBy(() -> LlmPurpose.from("NOPE"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(LlmErrors.PURPOSE_INVALID));
        assertThatThrownBy(() -> LlmPurpose.from("")).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> LlmPurpose.from(null)).isInstanceOf(BizException.class);
    }
}
