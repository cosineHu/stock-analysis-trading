package com.cosine.stock.app.event;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.event.EventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentscope.core.model.Model;

import java.time.LocalDate;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 事件影响分析单测（票 M8-02）：五元组/verdict 归一降级面（纯函数）+ 幂等复用
 * 与 fail-closed（EventRepository 桩 + model=null）。真实 LLM 链走 e2e（票05）。
 */
class EventAnalysisExeTest {

    private static final ObjectMapperProbe JSON = new ObjectMapperProbe();

    /** model=null 构造（fail-closed 面）；纯函数经包内可见方法测。 */
    private EventAnalysisExe nullModelExe() {
        return new EventAnalysisExe(null, () -> Optional.empty(), null, (Model) null,
                new EventRepository(null), FuyaoKeyResolver.fixed(null, null), "", "", "test-model");
    }

    private static final class ObjectMapperProbe {
        String writeValueAsString(Object o) {
            try {
                return new ObjectMapper().writeValueAsString(o);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    void buildUserSegmentContainsEventFactsAndHonestMarkers() {
        EventAnalysisExe exe = nullModelExe();
        EventRepository.EventRow event = new EventRepository.EventRow(
                "ew-2026-10", "earnings_window", "三季报披露窗口", LocalDate.of(2026, 10, 9),
                LocalDate.of(2026, 10, 31), "全市场", "rule", "法定披露截止 10-31",
                null, null);
        String segment = exe.buildUserSegmentForTest(event);
        assertThat(segment).contains("三季报披露窗口")
                .contains("2026-10-09")
                .contains("交易日历不可用")
                .contains("不得编造具体数字");
    }

    @Test
    void provenanceAssemblesFiveKeysWithFixedCoverage() {
        EventAnalysisExe exe = nullModelExe();
        EventVerdict verdict = new EventVerdict();
        verdict.direction = "利好";
        verdict.intensity = 3;
        verdict.confidence = "medium";
        verdict.riskNotice = null;   // 触发兜底文案
        var provenance = exe.provenanceForTest(verdict);
        assertThat(provenance).containsKeys(
                "data_coverage", "confidence", "generated_at", "model", "risk_notice");
        assertThat(provenance.get("data_coverage")).isEqualTo(0.3);
        assertThat(provenance.get("confidence")).isEqualTo("MEDIUM");
        assertThat((String) provenance.get("risk_notice")).contains("不构成投资建议");
    }

    @Test
    void toVerdictDegradesGracefullyOnNullReply() {
        EventAnalysisExe exe = nullModelExe();
        EventVerdict verdict = exe.toVerdictForTest(null, "raw text");
        assertThat(verdict.direction).isEqualTo("中性");
        assertThat(verdict.degraded).isTrue();
        assertThat(verdict.rawText).isEqualTo("raw text");
        assertThat(verdict.riskNotice).contains("不构成投资建议");
    }
}
